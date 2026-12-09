package tachiyomi.source.local.io

import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.parseDavDocument
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

internal class RemoteWebDav(clientBuilder: OkHttpClient.Builder = OkHttpClient.Builder()) {
    // DAV logins are independent of extension cookies and HTTP header logging.
    private val client = clientBuilder
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private val fileClient = client.newBuilder()
        .followSslRedirects(true)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            if (request.url.isHttps && response.isRedirect &&
                response.header("Location")?.let(request.url::resolve)?.isHttps == false
            ) {
                response.close()
                throw IOException("WebDAV file redirect from HTTPS to HTTP was blocked")
            }
            response
        }
        .build()

    private val rangeClient = fileClient.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            var response = chain.proceed(request)
            for (attempt in 1..RANGE_MAX_RETRIES) {
                if (response.code !in RETRYABLE_RANGE_CODES || chain.call().isCanceled()) break
                response.close()
                try {
                    Thread.sleep(RANGE_RETRY_INTERVAL_MS)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("WebDAV byte range retry interrupted").apply { initCause(error) }
                }
                if (chain.call().isCanceled()) throw IOException("WebDAV byte range request canceled")
                response = chain.proceed(request)
            }
            response
        }
        .build()

    suspend fun list(connection: RemoteComicConnection, path: List<String>): List<RemoteComicEntry> {
        val request = request(connection, path, directory = true)
            .header("Depth", "1")
            .method("PROPFIND", properties)
            .build()
        return client.newCall(request).await().use { response ->
            if (response.code != 207) throw IOException("WebDAV directory listing failed (HTTP ${response.code})")
            val source = response.body.source()
            if (source.request(MAX_LIST_BYTES + 1L)) throw IOException("WebDAV directory listing is too large")
            parseListing(response.request.url, source.inputStream())
        }
    }

    fun open(connection: RemoteComicConnection, path: List<String>): InputStream =
        openResponse(fileClient.newCall(request(connection, path).get().build()).execute())

    suspend fun download(connection: RemoteComicConnection, path: List<String>): InputStream =
        openResponse(fileClient.newCall(request(connection, path).get().build()).await())

    suspend fun openArchive(
        connection: RemoteComicConnection,
        path: List<String>,
        probeBytes: Int = 1,
    ): RemoteArchiveSource {
        require(probeBytes > 0)
        val request = request(connection, path).header("Accept-Encoding", "identity").get().build()
        val probeEnd = probeBytes.toLong() - 1
        val call = rangeClient.newCall(request.newBuilder().header("Range", "bytes=0-$probeEnd").build())
        return call.await().use { response ->
            if (response.code == 200) {
                call.cancel()
                throw RemoteRangeUnsupportedException()
            }
            val size = response.validateRange(call, start = 0, end = probeEnd)
            val prefix = ByteArray(minOf(size, probeBytes.toLong()).toInt())
            response.readRange(call, prefix, prefix.size)
            val validator = response.header("ETag")?.let { ArchiveValidator("ETag", it) }
                ?: response.header("Last-Modified")?.let { ArchiveValidator("Last-Modified", it) }
            ArchiveSource(request, size, validator, prefix)
        }
    }

    private inner class ArchiveSource(
        private val request: Request,
        override val size: Long,
        private val validator: ArchiveValidator?,
        private val prefix: ByteArray,
    ) : RemoteArchiveSource {
        override val cacheVersion: String? = validator?.ifRange
        private val lock = Any()
        private val calls = mutableSetOf<Call>()
        private var closed = false

        override fun read(offset: Long, data: ByteArray, length: Int): Int {
            require(offset >= 0 && length in 0..data.size)
            if (offset >= size || length == 0) return 0
            val count = (size - offset).coerceAtMost(length.toLong()).toInt()
            val cached = (prefix.size - offset).coerceIn(0L, count.toLong()).toInt()
            val start = offset + cached
            val end = offset + count - 1
            val call = synchronized(lock) {
                if (closed) throw IOException("WebDAV archive was closed")
                if (cached > 0) prefix.copyInto(data, startIndex = offset.toInt(), endIndex = start.toInt())
                if (cached == count) return count
                val rangeRequest = request.newBuilder().header("Range", "bytes=$start-$end").apply {
                    validator?.ifRange?.let { header("If-Range", it) }
                }.build()
                rangeClient.newCall(rangeRequest).also(calls::add)
            }
            try {
                return call.execute().use { response ->
                    if (response.code == 416 || (response.code == 200 && validator?.ifRange != null)) {
                        archiveChanged()
                    }
                    val total = response.validateRange(call, start, end)
                    if (total != size || validator?.matches(response) == false) archiveChanged()
                    response.readRange(call, data, count - cached, destinationOffset = cached)
                    count
                }
            } finally {
                synchronized(lock) { calls.remove(call) }
            }
        }

        private fun archiveChanged(): Nothing {
            close()
            throw IOException("WebDAV archive changed while being read")
        }

        override fun close() {
            val pending = synchronized(lock) {
                closed = true
                calls.toList()
            }
            pending.forEach(Call::cancel)
        }
    }

    private data class ArchiveValidator(val header: String, val value: String) {
        val ifRange = value.takeIf { header == "ETag" && it.startsWith('"') && it.endsWith('"') }

        fun matches(response: Response): Boolean = response.header(header)?.let { it == value } ?: true
    }

    private fun Response.validateRange(call: Call, start: Long, end: Long): Long {
        if (code != 206) {
            call.cancel()
            throw IOException("WebDAV server did not return a byte range (HTTP $code)")
        }
        val range = header("Content-Range")?.trim()?.let(contentRange::matchEntire)?.groupValues
        val total = range?.get(3)?.toLongOrNull()
        val encoding = header("Content-Encoding")
        if (range == null || total == null || total <= start || range[1].toLongOrNull() != start ||
            range[2].toLongOrNull() != minOf(end, total - 1) ||
            (encoding != null && !encoding.equals("identity", ignoreCase = true))
        ) {
            call.cancel()
            throw IOException("WebDAV server returned an invalid byte range")
        }
        return total
    }

    private fun Response.readRange(call: Call, data: ByteArray, length: Int, destinationOffset: Int = 0) {
        val contentLength = body.contentLength()
        if (contentLength >= 0 && contentLength != length.toLong()) {
            call.cancel()
            throw IOException("WebDAV server returned an incorrect byte range length")
        }
        val input = DataInputStream(body.byteStream())
        input.readFully(data, destinationOffset, length)
        if (input.read() != -1) {
            call.cancel()
            throw IOException("WebDAV server returned an incorrect byte range length")
        }
    }

    private fun openResponse(response: Response): InputStream {
        if (response.code != 200) {
            response.close()
            throw IOException("WebDAV file read failed (HTTP ${response.code})")
        }
        return object : FilterInputStream(response.body.byteStream()) {
            override fun close() = response.close()
        }
    }

    private fun request(
        connection: RemoteComicConnection,
        path: List<String>,
        directory: Boolean = false,
    ): Request.Builder {
        val url = connection.endpoint.newBuilder().apply {
            if (connection.endpoint.pathSegments.last().isEmpty()) {
                removePathSegment(connection.endpoint.pathSegments.lastIndex)
            }
            path.forEach(::addPathSegment)
            if (directory) addPathSegment("")
        }.build()
        return Request.Builder().url(url).apply {
            if (connection.username.isNotEmpty() || connection.password.isNotEmpty()) {
                header("Authorization", Credentials.basic(connection.username, connection.password))
            }
        }
    }

    private fun parseListing(url: HttpUrl, input: InputStream): List<RemoteComicEntry> {
        val root = parseDavDocument(input).documentElement
        if (root.namespaceURI != DAV ||
            root.localName != "multistatus"
        ) {
            throw IOException("Invalid WebDAV directory listing")
        }
        val base = url.pathSegments.dropLastWhile(String::isEmpty)
        val items = root.getElementsByTagNameNS(DAV, "response")
        return buildList {
            for (index in 0 until items.length) {
                val item = items.item(index) as Element
                val href = item.text("href") ?: continue
                val resource = url.resolve(href) ?: continue
                if (resource.scheme != url.scheme || resource.host != url.host || resource.port != url.port) continue
                val path = resource.pathSegments.dropLastWhile(String::isEmpty)
                if (path.size != base.size + 1 || path.dropLast(1) != base ||
                    !isRemotePathComponent(path.last())
                ) {
                    continue
                }
                val props = item.getElementsByTagNameNS(DAV, "propstat")
                var directory = false
                var modified = 0L
                var available = false
                for (propIndex in 0 until props.length) {
                    val prop = props.item(propIndex) as Element
                    val status = prop.text("status")?.split(' ', limit = 3)?.getOrNull(1)?.toIntOrNull()
                    if (status == null || status !in 200..299) continue
                    available = true
                    directory = directory || prop.getElementsByTagNameNS(DAV, "collection").length > 0
                    prop.text("getlastmodified")?.let { date ->
                        modified = runCatching {
                            ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                        }.getOrDefault(modified)
                    }
                }
                if (available) add(RemoteComicEntry(path.last(), directory, modified))
            }
        }.distinctBy { it.name }
    }

    private fun Element.text(name: String): String? =
        getElementsByTagNameNS(DAV, name).item(0)?.textContent?.trim()

    companion object {
        private const val RANGE_MAX_RETRIES = 5
        private const val RANGE_RETRY_INTERVAL_MS = 2_000L
        private val RETRYABLE_RANGE_CODES = setOf(500, 502, 503, 504)
        private const val DAV = "DAV:"
        private const val MAX_LIST_BYTES = 8 * 1024 * 1024
        private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        private val properties = """
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getlastmodified/></d:prop></d:propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
}
