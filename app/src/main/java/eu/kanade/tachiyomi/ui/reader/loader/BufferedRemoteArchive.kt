package eu.kanade.tachiyomi.ui.reader.loader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import tachiyomi.source.local.io.RemoteArchiveSource
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** Shares a bounded cache between the archive index, page reads, and previews. */
internal class BufferedRemoteArchive(
    private val source: RemoteArchiveSource,
    private val blockSize: Int = 256 * 1024,
) : Closeable {
    init {
        require(blockSize > 0)
    }

    val size: Long get() = source.size
    val cacheVersion: String? get() = source.cacheVersion

    private val blocks = LinkedHashMap<Long, ByteArray>(MAX_BLOCKS, 0.75f, true)
    private var closed = false

    fun selectPage(index: Int) {
        synchronized(blocks) {
            if (!closed) pageRanges.selectPage(this, index)
        }
    }

    fun read(offset: Long, data: ByteArray, length: Int): Int = read(offset, data, 0, length)

    fun openStream(): InputStream = object : InputStream() {
        private var offset = 0L
        private val singleByte = ByteArray(1)

        override fun read(): Int = if (read(singleByte, 0, 1) == 1) singleByte[0].toInt() and 0xFF else -1

        override fun read(data: ByteArray, start: Int, length: Int): Int {
            if (length == 0) return 0
            val count = this@BufferedRemoteArchive.read(offset, data, start, length)
            offset += count
            return if (count > 0) count else -1
        }

        override fun skip(count: Long): Long {
            val skipped = count.coerceIn(0L, size - offset)
            offset += skipped
            return skipped
        }
    }

    fun openPageRange(pageIndex: Int, offset: Long, length: Long): InputStream {
        require(offset in 0..size && length in 0..(size - offset))
        return object : InputStream() {
            private val end = offset + length
            private val windowSize = if (length in (MIN_PARALLEL_BYTES + 1)..PAGE_RANGE_SIZE) {
                (length + 1) / 2
            } else {
                PAGE_RANGE_SIZE
            }
            private val pending = ArrayDeque<FutureTask<ByteArray>>(PAGE_READ_AHEAD)
            private var nextOffset = offset
            private var window = ByteArray(0)
            private var position = 0

            override fun read(): Int {
                if (!hasData()) return -1
                return window[position++].toInt() and 0xFF
            }

            override fun read(data: ByteArray, start: Int, length: Int): Int {
                require(start >= 0 && length >= 0 && start <= data.size - length)
                if (length == 0) return 0
                if (!hasData()) return -1
                val count = minOf(length, window.size - position)
                window.copyInto(data, start, position, position + count)
                position += count
                return count
            }

            private fun hasData(): Boolean {
                if (position < window.size) return true
                queueWindows()
                val request = pending.firstOrNull() ?: return false
                window = try {
                    request.get()
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
                pending.removeFirst()
                queueWindows()
                position = 0
                return true
            }

            private fun queueWindows() {
                while (pending.size < PAGE_READ_AHEAD && nextOffset < end) {
                    val start = nextOffset
                    val count = minOf(windowSize, end - start).toInt()
                    nextOffset += count
                    val request = synchronized(blocks) {
                        if (closed) throw IOException("Remote archive is closed")
                        pageRanges.submit(this@BufferedRemoteArchive, pageIndex) {
                            ByteArray(count).also { readPageWindow(start, it) }
                        }
                    }
                    pending.addLast(request)
                }
            }

            override fun close() {
                pending.forEach { it.cancel(true) }
                pending.clear()
            }
        }
    }

    private fun readPageWindow(offset: Long, data: ByteArray) {
        synchronized(blocks) {
            if (closed) throw IOException("Remote archive is closed")
            val blockOffset = offset / blockSize * blockSize
            val cached = blocks[blockOffset]
            val start = (offset - blockOffset).toInt()
            if (cached != null && data.size <= cached.size - start) {
                cached.copyInto(data, startIndex = start, endIndex = start + data.size)
                return
            }
        }
        readFromSource(offset, data)
    }

    private fun read(offset: Long, data: ByteArray, start: Int, length: Int): Int {
        require(offset >= 0 && start >= 0 && length >= 0 && start <= data.size - length)
        val count = (size - offset).coerceIn(0, length.toLong()).toInt()
        var copied = 0
        while (copied < count) {
            val position = offset + copied
            val blockOffset = position / blockSize * blockSize
            val block = blockAt(blockOffset)
            val inBlock = (position - blockOffset).toInt()
            val bytes = minOf(count - copied, block.size - inBlock)
            block.copyInto(data, start + copied, inBlock, inBlock + bytes)
            copied += bytes
        }
        return count
    }

    private fun blockAt(offset: Long): ByteArray {
        synchronized(blocks) {
            if (closed) throw IOException("Remote archive is closed")
            blocks[offset]?.let { return it }
        }
        val bytes = ByteArray(minOf(blockSize.toLong(), size - offset).toInt())
        readFromSource(offset, bytes)
        return synchronized(blocks) {
            if (closed) throw IOException("Remote archive is closed")
            blocks.getOrPut(offset) { bytes }.also {
                if (blocks.size > MAX_BLOCKS) blocks.remove(blocks.keys.first())
            }
        }
    }

    private fun readFromSource(offset: Long, data: ByteArray) {
        if (source.read(offset, data, data.size) != data.size) {
            throw IOException("Remote archive ended before its reported size")
        }
    }

    override fun close() {
        synchronized(blocks) {
            if (closed) return
            closed = true
            blocks.clear()
        }
        pageRanges.cancel(this)
        source.close()
    }

    private companion object {
        const val MAX_BLOCKS = 8
        const val PAGE_RANGE_SIZE = 2L * 1024 * 1024
        const val MIN_PARALLEL_BYTES = 1024L * 1024
        const val PAGE_READ_AHEAD = 4
        val pageRanges = RemotePageRangeScheduler(Dispatchers.IO.asExecutor())
    }
}
