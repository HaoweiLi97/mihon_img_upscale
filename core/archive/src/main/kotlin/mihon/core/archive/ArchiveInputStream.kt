package mihon.core.archive

import android.system.OsConstants
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import mihon.core.archive.ArchiveEntry as MihonArchiveEntry

internal class ArchiveInputStream(
    openArchive: (Long) -> Unit,
    private val onClosed: (ArchiveInputStream) -> Unit,
) : InputStream() {
    private var isClosed = false
    private val oneByteBuffer = ByteBuffer.allocateDirect(1)
    private val archive = Archive.readNew()

    init {
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray())
            openArchive(archive)
        } catch (error: Throwable) {
            runCatching { Archive.readFree(archive) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    @Synchronized
    override fun read(): Int {
        oneByteBuffer.clear()
        return if (readInto(oneByteBuffer) == -1) -1 else oneByteBuffer.get(0).toUByte().toInt()
    }

    @Synchronized
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        return readInto(ByteBuffer.wrap(b, off, len))
    }

    private fun readInto(buffer: ByteBuffer): Int {
        checkOpen()
        if (!buffer.hasRemaining()) return 0
        val start = buffer.position()
        Archive.readData(archive, buffer)
        val count = buffer.position() - start
        return if (count == 0) -1 else count
    }

    override fun close() {
        var notifyClosed = false
        try {
            synchronized(this) {
                if (isClosed) return
                isClosed = true
                notifyClosed = true
                Archive.readFree(archive)
            }
        } finally {
            if (notifyClosed) onClosed(this)
        }
    }

    @Synchronized
    fun getNextEntry(): MihonArchiveEntry? {
        checkOpen()
        return Archive.readNextHeader(archive).takeUnless { it == 0L }?.let { entry ->
            val name = ArchiveEntry.pathnameUtf8(entry) ?: ArchiveEntry.pathname(entry)?.decodeToString() ?: return null
            val isFile = ArchiveEntry.filetype(entry) == ArchiveEntry.AE_IFREG
            MihonArchiveEntry(name, isFile)
        }
    }

    private fun checkOpen() {
        if (isClosed) throw IOException("Archive entry stream is closed")
    }

    companion object {
        fun openSeekableTar(
            archive: Long,
            size: Long,
            readAt: (offset: Long, data: ByteArray, length: Int) -> Int,
        ) {
            if (size <= 0L) throw IOException("Remote archive is empty")
            Archive.readSupportFilterNone(archive)
            Archive.readSupportFormatTar(archive)
            Archive.readSetCallbackData(archive, ArchiveCursor(size, readAt))
            Archive.readSetReadCallback<ArchiveCursor>(archive) { _, cursor -> cursor.read() }
            Archive.readSetSkipCallback<ArchiveCursor>(archive) { _, cursor, request -> cursor.skip(request) }
            Archive.readSetSeekCallback<ArchiveCursor>(archive) { _, cursor, offset, whence ->
                cursor.seek(offset, whence)
            }
            Archive.readOpen1(archive)
        }
    }
}

private class ArchiveCursor(
    private val size: Long,
    private val readAt: (offset: Long, data: ByteArray, length: Int) -> Int,
) {
    private var position = 0L
    private val bytes = ByteArray(64 * 1024)
    // Libarchive may keep using this buffer until it next asks for data.
    private val buffer = ByteBuffer.allocateDirect(bytes.size)

    fun read(): ByteBuffer? {
        val requested = minOf(bytes.size.toLong(), size - position).toInt()
        if (requested == 0) return null
        val count = readAt(position, bytes, requested)
        if (count !in 1..requested) throw ArchiveException(Archive.ERRNO_FATAL, "Remote archive read was truncated")
        position += count
        buffer.clear()
        buffer.put(bytes, 0, count)
        buffer.flip()
        return buffer
    }

    fun skip(request: Long): Long {
        val skipped = request.coerceIn(0L, size - position)
        position += skipped
        return skipped
    }

    fun seek(offset: Long, whence: Int): Long {
        val base = when (whence) {
            OsConstants.SEEK_SET -> 0L
            OsConstants.SEEK_CUR -> position
            OsConstants.SEEK_END -> size
            else -> throw ArchiveException(Archive.ERRNO_FATAL, "Invalid remote archive seek origin")
        }
        if (offset !in -base..(size - base)) {
            throw ArchiveException(Archive.ERRNO_FATAL, "Remote archive seek is outside the file")
        }
        position = base + offset
        return position
    }
}
