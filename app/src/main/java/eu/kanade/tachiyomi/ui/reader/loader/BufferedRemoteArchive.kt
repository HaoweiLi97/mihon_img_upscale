package eu.kanade.tachiyomi.ui.reader.loader

import tachiyomi.source.local.io.RemoteArchiveSource
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** Shares a bounded cache between the archive index, page reads, and previews. */
internal class BufferedRemoteArchive(private val source: RemoteArchiveSource) : Closeable {
    val size: Long get() = source.size

    private val blocks = LinkedHashMap<Long, ByteArray>(MAX_BLOCKS, 0.75f, true)
    private var closed = false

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

    private fun read(offset: Long, data: ByteArray, start: Int, length: Int): Int {
        require(offset >= 0 && start >= 0 && length >= 0 && start <= data.size - length)
        val count = (size - offset).coerceIn(0, length.toLong()).toInt()
        var copied = 0
        while (copied < count) {
            val position = offset + copied
            val blockOffset = position / BLOCK_SIZE * BLOCK_SIZE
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
        val bytes = ByteArray(minOf(BLOCK_SIZE.toLong(), size - offset).toInt())
        if (source.read(offset, bytes, bytes.size) != bytes.size) {
            throw IOException("Remote archive ended before its reported size")
        }
        return synchronized(blocks) {
            if (closed) throw IOException("Remote archive is closed")
            blocks.getOrPut(offset) { bytes }.also {
                if (blocks.size > MAX_BLOCKS) blocks.remove(blocks.keys.first())
            }
        }
    }

    override fun close() {
        synchronized(blocks) {
            if (closed) return
            closed = true
            blocks.clear()
        }
        source.close()
    }

    private companion object {
        const val BLOCK_SIZE = 256 * 1024
        const val MAX_BLOCKS = 8
    }
}
