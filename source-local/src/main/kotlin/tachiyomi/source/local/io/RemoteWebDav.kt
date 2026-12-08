package tachiyomi.source.local.io

import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.parseDavDocument
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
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
        private const val DAV = "DAV:"
        private const val MAX_LIST_BYTES = 8 * 1024 * 1024
        private val properties = """
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getlastmodified/></d:prop></d:propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
}
