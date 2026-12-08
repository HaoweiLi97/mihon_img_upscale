package eu.kanade.tachiyomi.ui.reader.loader

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderCstrStrip
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import logcat.LogPriority
import mihon.core.archive.CstrArchive
import tachiyomi.core.common.util.system.logcat
import java.io.InputStream
import java.util.UUID

internal class CstrPageLoader private constructor(
    private val remote: BufferedRemoteArchive?,
    private val diskCache: ChapterCache?,
    private val cacheIdentity: String?,
    private val openArchive: () -> CstrArchive,
) : PageLoader() {
    constructor(file: UniFile) : this(null, null, null, { CstrArchive(file) })

    constructor(source: BufferedRemoteArchive, diskCache: ChapterCache, bookIdentity: String) : this(
        source,
        diskCache,
        "remote-cstr-v1|$bookIdentity|${source.size}|${source.cacheVersion ?: UUID.randomUUID()}",
        { CstrArchive(source.size, source::openStream, source::openPageRange) },
    )

    override var isLocal: Boolean = true
    private val originalImages = if (remote != null) {
        object : LruCache<Pair<Int, Int>, ByteArray>(MAX_CACHED_BYTES) {
            override fun sizeOf(key: Pair<Int, Int>, value: ByteArray): Int = value.size
        }
    } else {
        null
    }
    private val revisitPreviews = object : LruCache<Int, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount
    }

    fun revisitPreview(page: Int): Bitmap? = revisitPreviews.get(page)

    @Synchronized
    fun putRevisitPreview(page: Int, preview: Bitmap) {
        if (!isRecycled) revisitPreviews.put(page, preview)
    }

    override fun onPageSelected(page: ReaderPage) {
        remote?.selectPage(page.index)
    }

    override suspend fun getPages(): List<ReaderPage> {
        val archive = openArchive()
        return List(archive.pageCount) { index ->
            val stream = if (remote == null) {
                {
                    check(!isRecycled)
                    archive.openPage(index)
                }
            } else {
                cachedStream(index, FULL_PAGE) { archive.readPage(index) }
            }
            ReaderPage(index, stream = stream).apply {
                loadPreview = {
                    when {
                        isRecycled -> null
                        remote != null -> archive.readEmbeddedPreview(index)
                        else -> archive.readPreview(index)
                    }
                }
                if (remote != null) {
                    val width = archive.pageWidth(index)
                    cstrStrips = archive.stripHeights(index).mapIndexed { strip, height ->
                        ReaderCstrStrip(width, height, cachedStream(index, strip) { archive.readStrip(index, strip) })
                    }.takeIf { it.isNotEmpty() }
                }
                status = Page.State.Ready
            }
        }
    }

    private fun cachedStream(page: Int, strip: Int, read: () -> ByteArray): () -> InputStream {
        val cache = checkNotNull(originalImages)
        val key = page to strip
        val imageKey = "$cacheIdentity|$page|$strip"
        val readLock = Any()
        return {
            synchronized(readLock) {
                val cached = synchronized(this) {
                    check(!isRecycled)
                    cache.get(key)
                }
                val bytes = cached ?: (diskCache?.readImageBytes(imageKey) ?: readFromArchive(read, imageKey, page, strip))
                    .also { original ->
                        synchronized(this) {
                            if (!isRecycled && original.size <= MAX_CACHED_BYTES) cache.put(key, original)
                        }
                    }
                bytes.inputStream()
            }
        }
    }

    private fun readFromArchive(read: () -> ByteArray, diskKey: String, page: Int, strip: Int): ByteArray {
        val start = SystemClock.elapsedRealtime()
        return read().also { original ->
            logcat(LogPriority.INFO) {
                val label = if (strip == FULL_PAGE) "page ${page + 1}" else "page ${page + 1} strip ${strip + 1}"
                val elapsed = SystemClock.elapsedRealtime() - start
                "Remote CSTR $label read ${original.size} bytes in $elapsed ms"
            }
            diskCache?.cacheImageBytes(diskKey, original)
        }
    }

    @Synchronized
    override fun recycle() {
        super.recycle()
        originalImages?.evictAll()
        revisitPreviews.evictAll()
    }

    private companion object {
        const val FULL_PAGE = -1
        const val MAX_CACHED_BYTES = 32 * 1024 * 1024
    }
}
