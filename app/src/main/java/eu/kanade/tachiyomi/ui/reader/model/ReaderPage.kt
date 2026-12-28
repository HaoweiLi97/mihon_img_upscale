package eu.kanade.tachiyomi.ui.reader.model

import android.graphics.Bitmap
import eu.kanade.tachiyomi.source.model.Page
import java.io.InputStream

open class ReaderPage(
    index: Int,
    url: String = "",
    imageUrl: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(index, url, imageUrl, null), ReaderItem {

    open lateinit var chapter: ReaderChapter

    var fullPage: Boolean? = null
    var isolatedPage: Boolean = false
    var shiftedPage: Boolean = false
    var firstHalf: Boolean? = null

    var endPageConfidence: Int? = null
    var startPageConfidence: Int? = null

    var enhancementStream: (() -> InputStream)? = null
    var enhancementKeySuffix: String = ""

    /** True when the downloaded chapter was batch-upscaled, so in-reader enhancement is skipped. */
    var isUpscaled: Boolean = false
    var loadPreview: (() -> Bitmap?)? = null
    var cstrStrips: List<ReaderCstrStrip>? = null

    fun isFromSamePage(other: ReaderPage): Boolean {
        return index == other.index && chapter.chapter.id == other.chapter.chapter.id
    }

    /** Set by a viewer before the download; filled during [Page.State.DownloadImage]. */
    @Volatile
    var downloadStream: DownloadStream? = null
}

data class ReaderCstrStrip(val width: Int, val height: Int, val open: () -> InputStream)
