package eu.kanade.tachiyomi.ui.reader.loader

import android.os.SystemClock
import android.util.LruCache
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import logcat.LogPriority
import mihon.core.archive.CstrArchive
import tachiyomi.core.common.util.system.logcat

internal class CstrPageLoader(
    cacheOriginalPages: Boolean = false,
    private val openArchive: () -> CstrArchive,
) : PageLoader() {
    constructor(file: UniFile) : this(openArchive = { CstrArchive(file) })

    override var isLocal: Boolean = true
    private val originalPages = if (cacheOriginalPages) {
        object : LruCache<Int, ByteArray>(MAX_CACHED_BYTES) {
            override fun sizeOf(key: Int, value: ByteArray): Int = value.size
        }
    } else {
        null
    }

    override suspend fun getPages(): List<ReaderPage> {
        val archive = openArchive()
        return List(archive.pageCount) { index ->
            val readLock = Any()
            ReaderPage(index, stream = {
                check(!isRecycled)
                val cache = originalPages
                if (cache == null) {
                    archive.openPage(index)
                } else {
                    synchronized(readLock) {
                        val cached = synchronized(this) {
                            check(!isRecycled)
                            cache.get(index)
                        }
                        val bytes = cached ?: run {
                            val start = SystemClock.elapsedRealtime()
                            archive.readPage(index).also { original ->
                                synchronized(this) {
                                    if (!isRecycled && original.size <= MAX_CACHED_BYTES) cache.put(index, original)
                                }
                                logcat(LogPriority.INFO) {
                                    val elapsed = SystemClock.elapsedRealtime() - start
                                    "Remote CSTR page ${index + 1} read ${original.size} bytes in $elapsed ms"
                                }
                            }
                        }
                        bytes.inputStream()
                    }
                }
            }).apply {
                loadPreview = { if (isRecycled) null else archive.readPreview(index) }
                status = Page.State.Ready
            }
        }
    }

    @Synchronized
    override fun recycle() {
        super.recycle()
        originalPages?.evictAll()
    }

    private companion object {
        const val MAX_CACHED_BYTES = 32 * 1024 * 1024
    }
}
