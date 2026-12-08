package mihon.core.archive

import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel

internal class SeekableZipArchive(
    size: Long,
    readAt: (offset: Long, data: ByteArray, length: Int) -> Int,
) : ArchiveContent {
    private val channel = ArchiveChannel(size, readAt)
    private var zip: ZipFile? = null

    override fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T {
        val entries = synchronized(channel) { openZip().entriesInPhysicalOrder }
        return block(
            entries.asSequence().map { entry ->
                val mode = entry.unixMode and UnixStat.FILE_TYPE_FLAG
                ArchiveEntry(entry.name, !entry.isDirectory && (mode == 0 || mode == UnixStat.FILE_FLAG))
            },
        )
    }

    override fun getInputStream(entryName: String): InputStream? = synchronized(channel) {
        val archive = openZip()
        // Resolving the local header also changes the ZIP reader's shared channel position.
        archive.getEntriesInPhysicalOrder(entryName).firstOrNull()?.let(archive::getInputStream)
    }

    private fun openZip(): ZipFile {
        if (!channel.isOpen) throw ClosedChannelException()
        return zip ?: ZipFile.builder()
            .setSeekableByteChannel(channel)
            .setIgnoreLocalFileHeader(true)
            .get().also { zip = it }
    }

    override fun close() {
        synchronized(channel) {
            val archive = zip
            zip = null
            if (archive == null) channel.close() else archive.close()
        }
    }
}

private class ArchiveChannel(
    private val length: Long,
    private val readAt: (offset: Long, data: ByteArray, length: Int) -> Int,
) : SeekableByteChannel {
    private val buffer = ByteArray(64 * 1024)
    private var offset = 0L
    private var open = true

    @Synchronized
    override fun read(dst: ByteBuffer): Int {
        checkOpen()
        if (!dst.hasRemaining()) return 0
        if (offset >= length) return -1
        val bufferSpace = minOf(buffer.size, dst.remaining()).toLong()
        val requested = minOf(bufferSpace, length - offset).toInt()
        val count = readAt(offset, buffer, requested)
        if (count !in 1..requested) throw IOException("Remote ZIP read was truncated")
        dst.put(buffer, 0, count)
        offset += count
        return count
    }

    @Synchronized
    override fun size(): Long {
        checkOpen()
        return length
    }

    @Synchronized
    override fun position(): Long {
        checkOpen()
        return offset
    }

    @Synchronized
    override fun position(newPosition: Long): SeekableByteChannel {
        checkOpen()
        require(newPosition >= 0L)
        offset = newPosition
        return this
    }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    @Synchronized
    override fun isOpen(): Boolean = open

    @Synchronized
    override fun close() {
        open = false
    }

    private fun checkOpen() {
        if (!open) throw ClosedChannelException()
    }
}
