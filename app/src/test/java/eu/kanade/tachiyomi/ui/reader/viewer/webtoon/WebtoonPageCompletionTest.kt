package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class WebtoonPageCompletionTest {

    @Test
    fun `reports last page when advancing from an earlier page into the next chapter transition`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)
        val nextChapter = ReaderChapter(chapterModel(chapterId = 2))

        val result = lastPageReachedByAdvance(
            current = chapter.pages!![0],
            next = ChapterTransition.Next(chapter, nextChapter),
        )

        assertSame(chapter.pages!!.last(), result)
    }

    @Test
    fun `reports last page when advancing from an earlier page into the next chapter`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)
        val nextChapter = loadedChapter(chapterId = 2, pageCount = 2)

        val result = lastPageReachedByAdvance(
            current = chapter.pages!![1],
            next = nextChapter.pages!![0],
        )

        assertSame(chapter.pages!!.last(), result)
    }

    @Test
    fun `reports last page when entering the trailing transition without a next chapter`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)

        val result = lastPageReachedByAdvance(
            current = chapter.pages!![0],
            next = ChapterTransition.Next(chapter, null),
        )

        assertSame(chapter.pages!!.last(), result)
    }

    @Test
    fun `does not report when the current page is already the last page`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)

        val result = lastPageReachedByAdvance(
            current = chapter.pages!!.last(),
            next = ChapterTransition.Next(chapter, null),
        )

        assertNull(result)
    }

    @Test
    fun `does not report when moving to another page in the same chapter`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)

        assertNull(lastPageReachedByAdvance(chapter.pages!![0], chapter.pages!![1]))
        assertNull(lastPageReachedByAdvance(chapter.pages!![2], chapter.pages!![1]))
    }

    @Test
    fun `does not report when scrolling back into the previous chapter transition`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)
        val previousChapter = ReaderChapter(chapterModel(chapterId = 0))

        val result = lastPageReachedByAdvance(
            current = chapter.pages!![1],
            next = ChapterTransition.Prev(chapter, previousChapter),
        )

        assertNull(result)
    }

    @Test
    fun `does not report when there is no current page`() {
        val chapter = loadedChapter(chapterId = 1, pageCount = 3)

        assertNull(lastPageReachedByAdvance(null, chapter.pages!![0]))
        assertNull(lastPageReachedByAdvance(ChapterTransition.Prev(chapter, null), chapter.pages!![0]))
    }

    private fun chapterModel(chapterId: Long): Chapter = Chapter.create().copy(
        id = chapterId,
        mangaId = 1,
        url = "chapter-$chapterId",
        name = "Chapter $chapterId",
    )

    private fun loadedChapter(chapterId: Long, pageCount: Int): ReaderChapter {
        val chapter = ReaderChapter(chapterModel(chapterId))
        val pages = List(pageCount) { index ->
            ReaderPage(index).apply { this.chapter = chapter }
        }
        chapter.state = ReaderChapter.State.Loaded(pages)
        return chapter
    }
}
