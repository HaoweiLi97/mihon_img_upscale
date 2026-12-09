package tachiyomi.source.local.io

import java.io.Closeable
import java.io.IOException

class RemoteRangeUnsupportedException : IOException("WebDAV server did not return a byte range (HTTP 200)")

/** A session for reading an archive at arbitrary byte offsets. */
interface RemoteArchiveSource : Closeable {
    val size: Long

    /** A version for reusing cached data after this handle has closed, when available. */
    val cacheVersion: String? get() = null

    /** Fills up to [length] bytes, returning zero at EOF. A premature EOF is an error. */
    fun read(offset: Long, data: ByteArray, length: Int): Int
}
