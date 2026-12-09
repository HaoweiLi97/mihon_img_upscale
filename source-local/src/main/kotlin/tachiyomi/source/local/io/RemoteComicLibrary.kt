package tachiyomi.source.local.io

import android.content.Context
import android.net.Uri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import mihon.core.archive.CstrArchive
import tachiyomi.domain.storage.service.StoragePreferences
import java.io.EOFException
import java.io.File
import java.io.InputStream
import kotlin.coroutines.coroutineContext

@Inject
@SingleIn(AppScope::class)
class RemoteComicLibrary(private val context: Context, private val preferences: StoragePreferences) {
    private val webDav = RemoteWebDav()
    private val webDavCovers by lazy { RemoteWebDav() }
    private val smb = RemoteSmb()
    private val archives by lazy {
        File(context.cacheDir, "local-remote-archives").apply {
            mkdirs()
            // A previous process may have exited before its reader could recycle these files.
            listFiles { file -> file.isFile && file.name.startsWith(TEMP_PREFIX) }?.forEach(File::delete)
        }
    }

    private fun preference(protocol: RemoteComicProtocol) = when (protocol) {
        RemoteComicProtocol.WebDav -> preferences.localComicWebDav
        RemoteComicProtocol.Smb -> preferences.localComicSmb
    }

    fun connection(protocol: RemoteComicProtocol): RemoteComicConnection? =
        RemoteComicConnection.deserialize(protocol, preference(protocol).get())

    fun changes(protocol: RemoteComicProtocol): Flow<RemoteComicConnection?> =
        preference(protocol).changes().map { RemoteComicConnection.deserialize(protocol, it) }

    fun save(connection: RemoteComicConnection) = preference(connection.protocol).set(connection.serialize())

    fun remove(protocol: RemoteComicProtocol) = preference(protocol).delete()

    suspend fun list(connection: RemoteComicConnection, path: List<String>): List<RemoteComicEntry> {
        require(path.all(::isRemotePathComponent))
        val entries = when (connection.protocol) {
            RemoteComicProtocol.WebDav -> withContext(Dispatchers.IO) { webDav.list(connection, path) }
            RemoteComicProtocol.Smb -> runInterruptible(Dispatchers.IO) { smb.list(connection, path) }
        }
        return entries.filter {
            isRemotePathComponent(it.name) && !it.name.startsWith('.') &&
                (it.directory || it.image || LocalBook.isComicName(it.name))
        }.sortedWith { first, second ->
            if (first.directory != second.directory) {
                if (first.directory) -1 else 1
            } else {
                first.name.compareToCaseInsensitiveNaturalOrder(second.name)
            }
        }
    }

    fun bookUrl(connection: RemoteComicConnection, path: List<String>, directory: Boolean): String =
        Uri.Builder().scheme(BOOK_PREFIX.removeSuffix(":"))
            .authority(connection.protocol.id)
            .appendPath(connection.id)
            .appendPath(if (directory) "directory" else "archive")
            .apply { path.forEach(::appendPath) }
            .build().toString()

    fun resolve(url: String): RemoteComicBook? = resolve(url, allowImage = false)

    fun resolveThumbnail(url: String): RemoteComicBook? = resolve(url, allowImage = true)

    private fun resolve(url: String, allowImage: Boolean): RemoteComicBook? {
        if (!LocalBook.isRemoteBook(url)) return null
        val uri = Uri.parse(url)
        val protocol = RemoteComicProtocol.entries.firstOrNull { it.id == uri.authority } ?: return null
        val connection = connection(protocol) ?: return null
        val parts = uri.pathSegments
        if (parts.firstOrNull() != connection.id) return null
        val directory = when (parts.getOrNull(1)) {
            "directory" -> true
            "archive" -> false
            else -> return null
        }
        val path = parts.drop(2)
        if (!path.all(::isRemotePathComponent)) return null
        val name = path.lastOrNull().orEmpty()
        if (!directory && !LocalBook.isComicName(name) && !(allowImage && LocalBook.isImageName(name))) return null
        return RemoteComicBook(this, connection, path, directory)
    }

    internal fun openImage(connection: RemoteComicConnection, path: List<String>): InputStream =
        when (connection.protocol) {
            RemoteComicProtocol.WebDav -> webDav.open(connection, path)
            RemoteComicProtocol.Smb -> smb.open(connection, path)
        }

    internal suspend fun openArchive(
        connection: RemoteComicConnection,
        path: List<String>,
        probeBytes: Int,
        cover: Boolean = false,
    ): RemoteArchiveSource =
        when (connection.protocol) {
            RemoteComicProtocol.WebDav ->
                (if (cover) webDavCovers else webDav).openArchive(connection, path, probeBytes)
            RemoteComicProtocol.Smb -> smb.openArchive(connection, path)
        }

    internal suspend fun downloadArchive(connection: RemoteComicConnection, path: List<String>): File {
        var temporary: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val extension = path.last().substringAfterLast('.').lowercase()
                val file = File.createTempFile(TEMP_PREFIX, ".$extension", archives).also { temporary = it }
                val stream = when (connection.protocol) {
                    RemoteComicProtocol.WebDav -> webDav.download(connection, path)
                    RemoteComicProtocol.Smb -> smb.open(connection, path)
                }
                stream.use { input ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
                coroutineContext.ensureActive()
                file
            }
        } catch (error: Throwable) {
            temporary?.delete()
            throw error
        }
    }

    companion object {
        internal const val BOOK_PREFIX = "local-remote:"
        private const val TEMP_PREFIX = "archive-"
    }
}

data class RemoteComicEntry(val name: String, val directory: Boolean, val modified: Long) {
    val image: Boolean get() = !directory && LocalBook.isImageName(name)
}

class RemoteComicBook internal constructor(
    private val library: RemoteComicLibrary,
    private val connection: RemoteComicConnection,
    private val path: List<String>,
    val directory: Boolean,
) {
    val cacheIdentity: String get() = library.bookUrl(connection, path, directory)

    val title: String
        get() {
            val name = path.lastOrNull()
                ?: connection.endpoint.pathSegments.lastOrNull { it.isNotEmpty() }
                ?: connection.endpoint.host
            return if (directory) name else name.substringBeforeLast('.')
        }

    val archiveExtension: String get() = path.lastOrNull()?.substringAfterLast('.', "")?.lowercase().orEmpty()
    val hasCstrCover: Boolean get() = !directory && archiveExtension == "cstr"
    internal val image: Boolean get() = !directory && LocalBook.isImageName(path.last())

    companion object {
        fun supportsThumbnail(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in thumbnailExtensions

        private val thumbnailExtensions = setOf("cstr", "cbz", "zip", "epub", "tar", "cbt")
    }

    suspend fun entries(): List<RemoteComicEntry> {
        require(directory)
        return library.list(connection, path)
    }

    suspend fun images(): List<RemoteComicEntry> = entries().filter { it.image }

    internal fun child(entry: RemoteComicEntry): RemoteComicBook =
        RemoteComicBook(library, connection, path + entry.name, entry.directory)

    fun openImage(name: String): InputStream {
        require(directory && isRemotePathComponent(name) && LocalBook.isImageName(name))
        return library.openImage(connection, path + name)
    }

    internal fun openImage(): InputStream {
        require(image)
        return library.openImage(connection, path)
    }

    suspend fun openArchive(probeBytes: Int = 1, cover: Boolean = false): RemoteArchiveSource {
        require(!directory)
        return library.openArchive(connection, path, probeBytes, cover)
    }

    suspend fun openCstrCover(): InputStream = withContext(Dispatchers.IO) {
        require(hasCstrCover)
        library.openArchive(connection, path, CstrArchive.COVER_HEADER_BYTES, cover = true).use { source ->
            runInterruptible {
                CstrArchive.openRemoteCover(source.size) { offset, length ->
                    ByteArray(length).also {
                        if (source.read(offset, it, length) != length) throw EOFException("Truncated CSTR cover range")
                    }
                }
            }
        }
    }

    suspend fun downloadArchive(): File {
        check(!directory)
        return library.downloadArchive(connection, path)
    }
}
