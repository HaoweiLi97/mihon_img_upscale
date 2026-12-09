package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.io.LocalBook

/**
 * Loader used to retrieve the [PageLoader] for a given chapter.
 */
class ChapterLoader(
    private val context: Context,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val chapterCache: ChapterCache,
    private val appScope: CoroutineScope,
    private val canLoadAhead: () -> Boolean,
    private val manga: Manga,
    private val source: Source,
    private val useStrips: (ReaderPage) -> Boolean = { false },
) {

    /**
     * Assigns the chapter's page loader and loads the its pages. Returns immediately if the chapter
     * is already loaded.
     */
    suspend fun loadChapter(chapter: ReaderChapter, initialPageIndex: Int? = null) {
        if (chapterIsReady(chapter)) {
            return
        }

        chapter.state = ReaderChapter.State.Loading
        withContext(Dispatchers.IO) {
            logcat { "Loading pages for ${chapter.chapter.name}" }
            var ownedLoader: PageLoader? = null
            try {
                // Online loaders start downloading as soon as their page list is available.
                chapter.requestedPage = initialPageIndex ?: if (!chapter.chapter.read) {
                    chapter.chapter.lastPageRead
                } else {
                    chapter.requestedPage
                }
                val loader = getPageLoader(chapter)
                ownedLoader = loader
                chapter.pageLoader = loader

                val pages = loader.getPages()
                    .onEach { it.chapter = chapter }

                if (pages.isEmpty()) {
                    throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                }

                chapter.requestedPage = chapter.requestedPage.coerceIn(pages.indices)

                chapter.state = ReaderChapter.State.Loaded(pages)
            } catch (e: Throwable) {
                if (ownedLoader != null && chapter.pageLoader === ownedLoader) {
                    chapter.pageLoader = null
                    ownedLoader.recycle()
                }
                chapter.state = ReaderChapter.State.Error(e)
                throw e
            }
        }
    }

    /**
     * Checks [chapter] to be loaded based on present pages and loader in addition to state.
     */
    private fun chapterIsReady(chapter: ReaderChapter): Boolean {
        return chapter.state is ReaderChapter.State.Loaded && chapter.pageLoader != null
    }

    /**
     * Returns the page loader to use for this [chapter].
     */
    private suspend fun getPageLoader(chapter: ReaderChapter): PageLoader {
        val dbChapter = chapter.chapter
        val isDownloaded = downloadManager.isChapterDownloadedOnDisk(dbChapter, manga, source)
        if (!isDownloaded && source !is LocalSource) {
            val archive = downloadManager.openSyncedChapterArchive(manga, dbChapter, source)
            if (archive != null) {
                return DownloadPageLoader(chapter, manga, source, downloadManager, downloadProvider, archive)
            }
        }
        return when {
            isDownloaded -> DownloadPageLoader(
                chapter,
                manga,
                source,
                downloadManager,
                downloadProvider,
            )
            source is LocalSource -> {
                val localChapter = dbChapter.toSChapter()
                source.getRemoteBook(localChapter)?.let {
                    RemoteComicPageLoader(context, it, appScope, chapterCache, canLoadAhead, useStrips)
                } ?: when (
                    val format = source.getFormat(localChapter)
                ) {
                    is Format.Directory -> DirectoryPageLoader(format.file, LocalBook.isBook(dbChapter.url))
                    is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
                    is Format.Cstr -> CstrPageLoader(format.file)
                    is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
                }
            }
            source is HttpSource -> HttpPageLoader(chapter, source, chapterCache, appScope, canLoadAhead)
            source is StubSource -> error(context.stringResource(MR.strings.source_not_installed, source.toString()))
            else -> error(context.stringResource(MR.strings.loader_not_implemented_error))
        }
    }
}
