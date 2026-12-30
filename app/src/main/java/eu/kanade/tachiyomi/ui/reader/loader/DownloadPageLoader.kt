package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.upscale.UPSCALE_MARKER_NAME
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancer
import mihon.core.archive.archiveReader
import tachiyomi.core.common.storage.extension
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.injectLazy

/**
 * Loader used to load a chapter from the downloaded chapters.
 */
internal class DownloadPageLoader(
    private val chapter: ReaderChapter,
    private val manga: Manga,
    private val source: Source,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val cloudArchive: UniFile? = null,
) : PageLoader() {

    private val context: Context by injectLazy()

    private var archivePageLoader: PageLoader? = null

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val dbChapter = chapter.chapter
        val chapterPath = cloudArchive ?: downloadProvider.findChapterDir(dbChapter, manga, source)
        return if (chapterPath?.isFile == true) {
            getPagesFromArchive(chapterPath)
        } else {
            getPagesFromDirectory(chapterPath)
        }
    }

    override fun recycle() {
        super.recycle()
        try {
            archivePageLoader?.recycle()
        } finally {
            cloudArchive?.delete()
        }
    }

    private suspend fun getPagesFromArchive(file: UniFile): List<ReaderPage> {
        val loader = if (file.extension.equals("cstr", true)) {
            CstrPageLoader(file)
        } else {
            ArchivePageLoader(file.archiveReader(context))
        }
        archivePageLoader = loader
        val pages = loader.getPages()
        if ((loader as? ArchivePageLoader)?.upscaled == true) {
            pages.forEach { it.isUpscaled = true }
        }
        return pages
    }

    private suspend fun getPagesFromDirectory(chapterPath: UniFile?): List<ReaderPage> {
        val upscaled = chapterPath?.isDirectory == true && chapterPath.findFile(UPSCALE_MARKER_NAME) != null
        val pages = downloadManager.buildPageList(source, manga, chapter.chapter)
        return pages.map { page ->
            ReaderPage(page.index, page.url, page.imageUrl) {
                context.contentResolver.openInputStream(page.uri ?: Uri.EMPTY)!!
            }.apply {
                status = Page.State.Ready
                isUpscaled = upscaled
            }
        }
    }

    private val preferences: eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences by uy.kohesive.injekt.injectLazy()

    override suspend fun loadPage(page: ReaderPage) {
        archivePageLoader?.loadPage(page)

        if (preferences.realCuganEnabled().get() && !page.isUpscaled) {
            ImageEnhancer.enhance(context, page)
        }
    }
}
