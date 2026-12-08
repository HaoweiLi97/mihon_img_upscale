package eu.kanade.tachiyomi.ui.reader.loader

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

class RemotePageRangeSchedulerTest {
    @Test
    fun `the latest selected page gets two reserved slots and skips cancelled work`() {
        val scheduled = ArrayDeque<Runnable>()
        val scheduler = RemotePageRangeScheduler(Executor(scheduled::addLast))
        val archive = Any()
        val completed = mutableListOf<Int>()
        fun submit(page: Int) = scheduler.submit(archive, page) {
            completed += page
            ByteArray(0)
        }

        submit(1)
        submit(2)
        submit(3).cancel(false)
        submit(6)
        submit(4)
        submit(4)
        submit(5)
        submit(5)
        assertEquals(2, scheduled.size)

        scheduler.selectPage(archive, 5)
        assertEquals(4, scheduled.size)
        scheduler.selectPage(archive, 4)
        repeat(4) { scheduled.removeFirst().run() }
        assertEquals(listOf(1, 2, 5, 5), completed)
        assertEquals(3, scheduled.size)

        repeat(3) { scheduled.removeFirst().run() }
        assertEquals(listOf(1, 2, 5, 5, 4, 4, 6), completed)
        assertEquals(0, scheduled.size)
    }
}
