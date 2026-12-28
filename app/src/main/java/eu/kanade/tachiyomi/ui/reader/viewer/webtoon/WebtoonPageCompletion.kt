package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage

/**
 * Returns the last page of the chapter being left when the reader advances past it, so the
 * chapter is still reported as completed even when the most-visible item jumps straight to a
 * chapter transition (long strip with a full-height transition after a short last page).
 */
internal fun lastPageReachedByAdvance(current: Any?, next: Any?): ReaderPage? {
    val currentPage = current as? ReaderPage ?: return null
    val pages = currentPage.chapter.pages ?: return null
    if (currentPage.index >= pages.lastIndex) return null

    val advancedPastChapter = when (next) {
        is ChapterTransition.Next -> next.from == currentPage.chapter
        is ReaderPage -> next.chapter != currentPage.chapter
        else -> false
    }
    return if (advancedPastChapter) pages.last() else null
}
