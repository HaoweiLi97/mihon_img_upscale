package eu.kanade.tachiyomi.data.upscale

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Name of the marker entry/file stored inside a chapter that was batch-upscaled. */
internal const val UPSCALE_MARKER_NAME = "mihon-upscale.json"

/** Content of [UPSCALE_MARKER_NAME]. Bump the version if the marker format changes. */
internal const val UPSCALE_MARKER_CONTENT = """{"version":1}"""

internal enum class UpscaleImageFormat(val extension: String) {
    JPEG("jpg"),
    PNG("png"),
    WEBP("webp"),
}

/**
 * Output format for a rewritten page. The original encoding family is kept so page names and
 * archive entry names stay valid.
 */
internal fun upscaleImageFormatFor(entryName: String): UpscaleImageFormat? =
    when (entryName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> UpscaleImageFormat.JPEG
        "png" -> UpscaleImageFormat.PNG
        "webp" -> UpscaleImageFormat.WEBP
        else -> null
    }

/** True when the file is an image the batch upscaler can decode and re-encode. */
internal fun isUpscaleSourceImage(entryName: String): Boolean = upscaleImageFormatFor(entryName) != null

/** True when a source image is above the configured skip limit and must be left untouched. */
internal fun exceedsUpscaleSkipLimit(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Boolean =
    (maxWidth > 0 && width > maxWidth) || (maxHeight > 0 && height > maxHeight)

/**
 * Size to prescale a source image to before upscaling so it fits the configured processing limit,
 * or null when the source already fits (or the limits are disabled).
 */
internal fun upscalePrescaleSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val widthRatio = if (maxWidth > 0) maxWidth.toFloat() / width else Float.POSITIVE_INFINITY
    val heightRatio = if (maxHeight > 0) maxHeight.toFloat() / height else Float.POSITIVE_INFINITY
    val ratio = min(widthRatio, heightRatio)
    if (ratio <= 0f || ratio >= 1f) return null
    return max(1, (width * ratio).roundToInt()) to max(1, (height * ratio).roundToInt())
}
