package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.core.archive.ArchiveReader
import mihon.core.archive.EpubReader
import mihon.core.archive.archiveReader
import tachiyomi.core.common.util.system.logcat
import tachiyomi.source.local.io.RemoteComicBook
import java.io.Closeable
import kotlin.coroutines.coroutineContext

internal class RemoteComicPageLoader(
    private val context: Context,
    private val book: RemoteComicBook,
    private val appScope: CoroutineScope,
    private val chapterCache: ChapterCache,
) : PageLoader() {
    override var isLocal: Boolean = true
    private val loadMutex = Mutex()
    private var opened: OpenArchive? = null
    private var archivePages: List<ReaderPage>? = null

    override suspend fun getPages(): List<ReaderPage> = loadMutex.withLock {
        synchronized(this) {
            check(!isRecycled)
            archivePages?.let { return@withLock it }
        }
        if (book.directory) {
            return@withLock book.images().mapIndexed { index, image ->
                ReaderPage(index, stream = {
                    check(!isRecycled)
                    book.openImage(image.name)
                }).apply { status = Page.State.Ready }
            }
        }

        val archive = when (val extension = book.archiveExtension) {
            "cstr", "cbz", "zip", "epub", "tar", "cbt" -> openStreamingArchive(extension)
            else -> openDownloadedArchive()
        }
        try {
            val pages = archive.loader.getPages()
            coroutineContext.ensureActive()
            synchronized(this) {
                check(!isRecycled)
                opened = archive
                archivePages = pages
            }
            pages
        } catch (error: Throwable) {
            runCatching(archive::close).exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private suspend fun openStreamingArchive(extension: String): OpenArchive {
        val source = if (extension == "cstr") {
            BufferedRemoteArchive(book.openArchive(CSTR_PREFIX_SIZE), blockSize = CSTR_PREFIX_SIZE)
        } else {
            BufferedRemoteArchive(book.openArchive())
        }
        return openWith(source) {
            when (extension) {
                "cstr" -> CstrPageLoader(source, chapterCache, book.cacheIdentity)
                "epub" -> {
                    val reader = ArchiveReader(source.size, ArchiveReader.StreamFormat.Zip, source::read)
                    try {
                        EpubPageLoader(EpubReader(reader))
                    } catch (error: Throwable) {
                        runCatching(reader::close).exceptionOrNull()?.let(error::addSuppressed)
                        throw error
                    }
                }
                "tar", "cbt" -> ArchivePageLoader(
                    ArchiveReader(source.size, ArchiveReader.StreamFormat.Tar, source::read),
                )
                else -> ArchivePageLoader(ArchiveReader(source.size, ArchiveReader.StreamFormat.Zip, source::read))
            }
        }
    }

    private suspend fun openDownloadedArchive(): OpenArchive {
        val file = book.downloadArchive()
        return openWith(Closeable { file.delete() }) {
            ArchivePageLoader(checkNotNull(UniFile.fromFile(file)).archiveReader(context))
        }
    }

    private inline fun openWith(resource: Closeable, createLoader: () -> PageLoader): OpenArchive = try {
        OpenArchive(createLoader(), resource)
    } catch (error: Throwable) {
        runCatching(resource::close).exceptionOrNull()?.let(error::addSuppressed)
        throw error
    }

    override fun onPageSelected(page: ReaderPage) {
        val loader = synchronized(this) { opened?.loader }
        loader?.onPageSelected(page)
    }

    internal fun cstrLoader(): CstrPageLoader? = synchronized(this) { opened?.loader as? CstrPageLoader }

    override fun recycle() {
        val archive = synchronized(this) {
            super.recycle()
            archivePages = null
            opened.also { opened = null }
        } ?: return
        appScope.launch(Dispatchers.IO) {
            runCatching(archive::close).onFailure { error ->
                logcat(LogPriority.WARN, error) { "Failed to close remote comic" }
            }
        }
    }

    private class OpenArchive(val loader: PageLoader, private val resource: Closeable) : Closeable {
        override fun close() {
            try {
                loader.recycle()
            } finally {
                resource.close()
            }
        }
    }

    private companion object {
        const val CSTR_PREFIX_SIZE = 64 * 1024
    }
}
