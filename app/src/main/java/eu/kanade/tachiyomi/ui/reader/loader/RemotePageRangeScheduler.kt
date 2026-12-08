package eu.kanade.tachiyomi.ui.reader.loader

import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException

/** Keeps slots available for the visible page while allowing nearby pages to prefetch. */
internal class RemotePageRangeScheduler(private val executor: Executor) {
    private val waiting = ArrayDeque<Request>()
    private val running = mutableSetOf<Request>()
    private var selectedOwner: Any? = null
    private var selectedPage = -1

    @Synchronized
    fun selectPage(owner: Any, page: Int) {
        selectedOwner = owner
        selectedPage = page
        dispatch()
    }

    @Synchronized
    fun submit(owner: Any, page: Int, read: () -> ByteArray): FutureTask<ByteArray> {
        return Request(owner, page, read).also {
            waiting += it
            dispatch()
        }
    }

    fun cancel(owner: Any) {
        val cancelled = synchronized(this) {
            if (selectedOwner === owner) selectedOwner = null
            val queued = waiting.filter { it.owner === owner }
            waiting.removeAll { it.owner === owner }
            val requested = queued + running.filter { it.owner === owner }
            dispatch()
            requested
        }
        cancelled.forEach { it.cancel(true) }
    }

    private fun isSelected(request: Request) = request.owner === selectedOwner && request.page == selectedPage

    private fun dispatch() {
        waiting.removeAll { it.isCancelled }
        while (running.size < MAX_ACTIVE) {
            val selected = waiting.indexOfFirst(::isSelected)
            val request = if (selected >= 0) {
                waiting.removeAt(selected)
            } else {
                if (running.count { !isSelected(it) } >= MAX_BACKGROUND) return
                waiting.removeFirstOrNull() ?: return
            }
            running += request
            try {
                executor.execute {
                    try {
                        request.run()
                    } finally {
                        finished(request)
                    }
                }
            } catch (error: RejectedExecutionException) {
                running.remove(request)
                request.reject(error)
            }
        }
    }

    @Synchronized
    private fun finished(request: Request) {
        running.remove(request)
        dispatch()
    }

    private inner class Request(
        val owner: Any,
        val page: Int,
        read: () -> ByteArray,
    ) : FutureTask<ByteArray>(Callable(read)) {
        override fun done() {
            if (!isCancelled) return
            synchronized(this@RemotePageRangeScheduler) {
                waiting.remove(this)
            }
        }

        fun reject(error: RejectedExecutionException) = setException(error)
    }

    private companion object {
        const val MAX_ACTIVE = 4
        const val MAX_BACKGROUND = 2
    }
}
