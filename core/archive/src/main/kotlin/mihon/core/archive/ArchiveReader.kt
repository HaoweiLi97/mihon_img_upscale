package mihon.core.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import me.zhanghai.android.libarchive.Archive
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

class ArchiveReader private constructor(private val content: ArchiveContent) : Closeable by content {
    constructor(pfd: ParcelFileDescriptor) : this(NativeArchiveContent(pfd))

    constructor(size: Long, format: StreamFormat, readAt: (offset: Long, data: ByteArray, length: Int) -> Int) : this(
        when (format) {
            StreamFormat.Zip -> SeekableZipArchive(size, readAt)
            StreamFormat.Tar -> NativeArchiveContent(size, readAt)
        },
    )

    enum class StreamFormat { Zip, Tar }

    fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T = content.useEntries(block)

    fun getInputStream(entryName: String): InputStream? = content.getInputStream(entryName)
}

internal interface ArchiveContent : Closeable {
    fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T
    fun getInputStream(entryName: String): InputStream?
}

private class NativeArchiveContent(
    private val openArchive: (Long) -> Unit,
    private val releaseArchive: () -> Unit,
) : ArchiveContent {
    constructor(pfd: ParcelFileDescriptor) : this(MappedArchive(pfd))

    private constructor(mapped: MappedArchive) : this(mapped::open, mapped::close)

    constructor(size: Long, readAt: (offset: Long, data: ByteArray, length: Int) -> Int) : this(
        openArchive = { archive -> ArchiveInputStream.openSeekableTar(archive, size, readAt) },
        releaseArchive = {},
    )

    private val streams = mutableSetOf<ArchiveInputStream>()
    private var closed = false

    override fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T = openStream().use {
        block(generateSequence { it.getNextEntry() })
    }

    override fun getInputStream(entryName: String): InputStream? {
        val archive = openStream()
        try {
            while (true) {
                val entry = archive.getNextEntry() ?: break
                if (entry.name == entryName) {
                    return archive
                }
            }
        } catch (error: Throwable) {
            runCatching { archive.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        archive.close()
        return null
    }

    @Synchronized
    private fun openStream(): ArchiveInputStream {
        if (closed) throw IOException("Archive is closed")
        return ArchiveInputStream(openArchive, ::removeStream).also(streams::add)
    }

    @Synchronized
    private fun removeStream(stream: ArchiveInputStream) {
        streams.remove(stream)
    }

    override fun close() {
        val openStreams = synchronized(this) {
            if (closed) return
            closed = true
            streams.toList()
        }
        var failure: Throwable? = null
        (openStreams + Closeable(releaseArchive)).forEach { resource ->
            try {
                resource.close()
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    private class MappedArchive(pfd: ParcelFileDescriptor) {
        private val size = pfd.statSize
        private val address = Os.mmap(0, size, OsConstants.PROT_READ, OsConstants.MAP_PRIVATE, pfd.fileDescriptor, 0)

        fun open(archive: Long) {
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readOpenMemoryUnsafe(archive, address, size)
        }

        fun close() = Os.munmap(address, size)
    }
}
