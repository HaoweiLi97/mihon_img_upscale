package tachiyomi.source.local.image

import android.content.Context
import android.graphics.Bitmap
import android.os.CancellationSignal
import android.util.LruCache
import ca.mpreg.imagedecoder.ImageDecoder
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import mihon.core.archive.ArchiveReader
import mihon.core.archive.CstrArchive
import mihon.core.archive.EpubReader
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.system.logcat
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.io.LocalBook
import tachiyomi.source.local.io.LocalBrowserFiles
import tachiyomi.source.local.io.RemoteComicBook
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes

/** Only visible tiles request covers. Serialize decoding to bound archive handles and bitmap memory. */
@Inject
@SingleIn(AppScope::class)
class LocalThumbnailLoader(private val context: Context) {
    private val directory by lazy { File(context.cacheDir, "local-thumbnails").apply { mkdirs() } }
    private val remoteSlots = Semaphore(2)
    private val remoteCoverLocks = Array(16) { Mutex() }
    private val folderThumbnails = LruCache<String, FolderThumbnail>(128)
    private var cachedBytes: Long? = null

    private val browserFiles = LocalBrowserFiles(context)
    private val localSlots = Semaphore(1)
    private val localCoverLock = Any()

    fun load(file: UniFile): File? {
        val name = file.name ?: return null
        val folder = file.isDirectory
        val entry = LocalBrowserFiles.Entry(
            name, file.uri, folder, !folder && LocalBook.isImageName(name), file.lastModified(), if (folder) 0 else file.length(),
        )
        return loadLocal(entry)
    }

    suspend fun load(entry: LocalBrowserFiles.Entry): File? = withContext(Dispatchers.IO) {
        localSlots.withPermit { loadLocal(entry) }
    }

    private fun loadLocal(entry: LocalBrowserFiles.Entry): File? {
        return try {
            val source = findCover(entry, depth = 0, CancellationSignal()) ?: return null
            val version = if (source.name.endsWith(".cstr", ignoreCase = true)) "cstr-v2:" else ""
            val target = thumbnailFile("$version${source.uri}:${source.modified}:${source.size}")
            synchronized(localCoverLock) {
                if (target.length() > 0) {
                    target.setLastModified(System.currentTimeMillis())
                    target
                } else {
                    UniFile.fromUri(context, source.uri)?.let(::readCover)?.let { saveThumbnail(target, it) }
                }
            }
        } catch (error: Exception) {
            logcat(throwable = error) { "Unable to load local thumbnail" }
            null
        }
    }

    internal fun remoteThumbnailFile(book: RemoteComicBook): File {
        val prefix = if (book.hasCstrCover || book.directory) "remote-comic-v2" else "remote-comic"
        return thumbnailFile("$prefix:${book.cacheIdentity}")
    }

    suspend fun load(book: RemoteComicBook, modified: Long = 0): File? = withContext(Dispatchers.IO) {
        remoteSlots.withPermit {
            val identity = book.cacheIdentity
            val folder = if (book.directory) folderThumbnails.get(identity) else null
            val now = System.currentTimeMillis()
            if (folder != null && folder.modified >= modified &&
                now - folder.checkedAt <= unversionedCoverLifetime && folder.file.length() > 0
            ) {
                return@withPermit folder.file
            }
            try {
                val source = findRemoteCover(book, modified, depth = 0) ?: return@withPermit null
                val target = remoteThumbnailFile(source.book)
                val lock = remoteCoverLocks[(target.name.hashCode() and Int.MAX_VALUE) % remoteCoverLocks.size]
                val thumbnail = lock.withLock {
                    val cachedAt = target.lastModified()
                    val current = if (source.modified > 0) cachedAt >= source.modified else now - cachedAt <= unversionedCoverLifetime
                    if (current && target.length() > 0) {
                        target
                    } else {
                        readRemoteCover(source.book)?.let { bitmap ->
                            saveThumbnail(target, bitmap).apply {
                                if (source.modified > lastModified()) setLastModified(source.modified)
                            }
                        }
                    }
                }
                if (book.directory && thumbnail != null) {
                    folderThumbnails.put(identity, FolderThumbnail(thumbnail, modified, System.currentTimeMillis()))
                }
                thumbnail
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(throwable = e) { "Unable to read remote comic cover" }
                folder?.file?.takeIf { it.length() > 0 } ?: remoteThumbnailFile(book).takeIf { it.length() > 0 }
            }
        }
    }

    private data class FolderThumbnail(val file: File, val modified: Long, val checkedAt: Long)

    private data class RemoteCover(val book: RemoteComicBook, val modified: Long)

    private suspend fun findRemoteCover(book: RemoteComicBook, modified: Long, depth: Int): RemoteCover? {
        if (!book.directory) return RemoteCover(book, modified)
        val entries = book.entries()
        val images = entries.filter { it.image }
        val cover = coverNames.firstNotNullOfOrNull { name ->
            images.firstOrNull { it.name.substringBeforeLast('.').equals(name, ignoreCase = true) }
        } ?: images.firstOrNull()
            ?: entries.firstOrNull { !it.directory && RemoteComicBook.supportsThumbnail(it.name) }
        if (cover != null) return RemoteCover(book.child(cover), cover.modified)
        if (depth < 2) {
            for (entry in entries.asSequence().filter { it.directory }.take(3)) {
                findRemoteCover(book.child(entry), entry.modified, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private suspend fun readRemoteCover(book: RemoteComicBook): Bitmap? {
        if (book.image) return runInterruptible { book.openImage().use(::decode) }
        if (book.hasCstrCover) return book.openCstrCover().use(::decodeCstrCover)
        val format = when (book.archiveExtension) {
            "cbz", "zip", "epub" -> ArchiveReader.StreamFormat.Zip
            "tar", "cbt" -> ArchiveReader.StreamFormat.Tar
            else -> return null
        }
        return book.openArchive(cover = true).use { source ->
            runInterruptible {
                ArchiveReader(source.size, format, source::read).use { reader ->
                    if (book.archiveExtension == "epub") {
                        val epub = EpubReader(reader)
                        epub.getImagesFromPages().firstOrNull()?.let { epub.getInputStream(it)?.use(::decode) }
                    } else {
                        readArchiveCover(reader)
                    }
                }
            }
        }
    }

    private fun thumbnailFile(identity: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(directory, "$key.jpg")
    }

    @Synchronized
    private fun saveThumbnail(target: File, bitmap: Bitmap): File {
        val previousSize = target.length()
        try {
            val temporary = File.createTempFile("thumbnail-", ".tmp", directory)
            try {
                temporary.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
                check(temporary.renameTo(target))
            } finally {
                temporary.delete()
            }
        } finally {
            bitmap.recycle()
        }
        // Recount on the first write and near the limit, including files removed by Android.
        val estimatedSize = cachedBytes?.let { it + target.length() - previousSize }
        cachedBytes = if (estimatedSize != null && estimatedSize <= MAX_CACHE_BYTES) estimatedSize else trimCache()
        return target
    }

    private fun findCover(entry: LocalBrowserFiles.Entry, depth: Int, signal: CancellationSignal): LocalBrowserFiles.Entry? {
        if (!entry.directory) return entry
        val children = browserFiles.list(entry.uri, signal)
        val cover = coverNames.firstNotNullOfOrNull { name ->
            children.firstOrNull { it.image && it.name.substringBeforeLast('.').equals(name, true) }
        }
        return cover ?: children.firstOrNull { it.image }
            ?: children.firstOrNull { !it.directory }
            ?: if (depth < 2) {
                children.asSequence().filter { it.directory }.take(8)
                    .firstNotNullOfOrNull { findCover(it, depth + 1, signal) }
            } else {
                null
            }
    }

    private fun readCover(file: UniFile): Bitmap? = when {
        LocalBook.isImage(file) -> file.openInputStream().use(::decode)
        Format.isCstr(file) -> CstrArchive(file).openCover().use(::decodeCstrCover)
        file.extension.equals("epub", true) -> file.epubReader(context).use { epub ->
            epub.getImagesFromPages().firstOrNull()?.let { epub.getInputStream(it)?.use(::decode) }
        }
        else -> file.archiveReader(context).use(::readArchiveCover)
    }

    private fun readArchiveCover(reader: ArchiveReader): Bitmap? {
        val entry = reader.useEntries { entries ->
            entries.filter { it.isFile && LocalBook.isImageName(it.name) }
                .minWithOrNull { first, second -> first.name.compareToCaseInsensitiveNaturalOrder(second.name) }
                ?.name
        }
        return entry?.let { reader.getInputStream(it)?.use(::decode) }
    }

    private fun decodeCstrCover(stream: InputStream): Bitmap = decode(stream, CstrArchive.COVER_MAX_HEIGHT)

    private fun decode(stream: InputStream): Bitmap = decode(stream, maxDimension = 640)

    private fun decode(stream: InputStream, maxDimension: Int): Bitmap = ImageDecoder.open(stream).use { decoder ->
        // Decode at thumbnail resolution, including the reader's AVIF/JXL/HEIF codecs.
        var sample = 1
        while (maxOf(decoder.width, decoder.height) / sample > maxDimension) sample *= 2
        decoder.decodeToBitmap(null, sample)
    }

    private fun trimCache(): Long {
        val files = directory.listFiles { file -> file.extension == "jpg" }.orEmpty()
        var size = files.sumOf { it.length() }
        if (size <= MAX_CACHE_BYTES) return size

        // Leave room for the next batch of covers before scanning the directory again.
        val oldestFirst = files.map { it to it.lastModified() }.sortedBy { it.second }
        for ((file, _) in oldestFirst) {
            if (size <= MAX_CACHE_BYTES - CACHE_TRIM_HEADROOM_BYTES) break
            val length = file.length()
            if (file.delete()) size -= length
        }
        return size
    }

    private companion object {
        const val MAX_CACHE_BYTES = 4L * 1024 * 1024 * 1024
        const val CACHE_TRIM_HEADROOM_BYTES = 128L * 1024 * 1024
        val unversionedCoverLifetime = 5.minutes.inWholeMilliseconds
        val coverNames = listOf("cover", "folder", "poster")
    }
}
