package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.io.RemoteComicBook
import java.io.File

internal class RemoteComicPageLoader(private val context: Context, private val book: RemoteComicBook) : PageLoader() {
    override var isLocal: Boolean = true
    private var archive: OpenArchive? = null

    override suspend fun getPages(): List<ReaderPage> {
        if (book.directory) {
            return book.images().mapIndexed { index, image ->
                ReaderPage(index, stream = {
                    check(!isRecycled)
                    book.openImage(image.name)
                }).apply { status = Page.State.Ready }
            }
        }

        val file = book.downloadArchive()
        var loader: PageLoader? = null
        try {
            val format = Format.valueOf(checkNotNull(UniFile.fromFile(file)))
            loader = when (format) {
                is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
                is Format.Cstr -> CstrPageLoader(format.file)
                is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
                is Format.Directory -> error("Expected a comic archive")
            }
            val pages = loader.getPages()
            synchronized(this) {
                check(!isRecycled)
                archive = OpenArchive(file, loader)
            }
            return pages
        } catch (error: Throwable) {
            try {
                loader?.recycle()
            } finally {
                file.delete()
            }
            throw error
        }
    }

    @Synchronized
    override fun recycle() {
        super.recycle()
        archive?.let {
            archive = null
            try {
                it.loader.recycle()
            } finally {
                it.file.delete()
            }
        }
    }

    private data class OpenArchive(val file: File, val loader: PageLoader)
}
