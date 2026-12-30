package eu.kanade.tachiyomi.data.upscale

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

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
 * Upper bound on upscaled page pixels for one batch page (16 MP ≈ 64 MB ARGB bitmap). Keeps a
 * page inside the reader's strip budget so large webtoon pages stay cached instead of being freed
 * and re-decoded every time they scroll off screen.
 */
internal const val MAX_BATCH_OUTPUT_PIXELS = 16_000_000L

/** Largest side Android's WebP encoder can write; bigger bitmaps fail to encode. */
internal const val MAX_BATCH_OUTPUT_DIMENSION = 16_383

/**
 * Size to prescale a source image to before a batch upscale so the output bitmap stays within
 * [MAX_BATCH_OUTPUT_PIXELS] and [MAX_BATCH_OUTPUT_DIMENSION] (the WebP encoder limit), or null when
 * the source can be processed as-is.
 *
 * Unlike the reader's processing limit, this never shrinks a long page (webtoon strips) below its
 * source resolution: the reader's default 1600px limit would downscale a 900x5000 page and produce
 * an output that is blurrier and smaller than the original.
 */
internal fun batchPrescaleSize(width: Int, height: Int, scale: Int): Pair<Int, Int>? {
    if (width <= 0 || height <= 0 || scale <= 0) return null
    val maxInputDimension = MAX_BATCH_OUTPUT_DIMENSION / scale
    if (maxInputDimension <= 0) return null
    val maxInputPixels = MAX_BATCH_OUTPUT_PIXELS / (scale.toLong() * scale)
    val dimensionRatio = minOf(
        maxInputDimension.toDouble() / width,
        maxInputDimension.toDouble() / height,
    )
    val pixelRatio = sqrt(maxInputPixels.toDouble() / (width.toDouble() * height.toDouble()))
    val ratio = minOf(1.0, dimensionRatio, pixelRatio)
    if (ratio >= 1.0) return null
    return max(1, floor(width * ratio).toInt()) to max(1, floor(height * ratio).toInt())
}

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
