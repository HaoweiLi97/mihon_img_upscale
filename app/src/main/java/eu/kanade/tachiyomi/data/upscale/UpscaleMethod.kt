package eu.kanade.tachiyomi.data.upscale

import eu.kanade.tachiyomi.util.waifu2x.Waifu2x

/**
 * One batch enhancement choice: a built-in model preset. The values map onto the same model,
 * scale, denoise level and style settings the reader's image enhancement uses.
 */
enum class UpscaleMethod(
    val model: Int,
    val scale: Int,
    val noise: Int,
    val esrganStyle: Int,
    val label: String,
) {
    REAL_ESRGAN_ANIME(
        Waifu2x.MODEL_REAL_ESRGAN_ANIME, 2, 0, Waifu2x.REAL_ESRGAN_STYLE_ANIME,
        "Real-ESRGAN Anime · 2x",
    ),
    REALCUGAN_PRO_CONSERVATIVE(1, 2, 4, 0, "Real-CUGAN Pro · 2x · Conservative"),
    REALCUGAN_SE_CONSERVATIVE(0, 2, 4, 0, "Real-CUGAN SE · 2x · Conservative"),
    REALCUGAN_SE_4X(0, 4, 0, 0, "Real-CUGAN SE · 4x"),
    REAL_ESRGAN_PHOTO(
        Waifu2x.MODEL_REAL_ESRGAN_ANIME, 2, 0, Waifu2x.REAL_ESRGAN_STYLE_PHOTO,
        "Real-ESRGAN Photo · 2x",
    ),
    REALCUGAN_NOSE(3, 2, 0, 0, "Real-CUGAN Nose · 2x"),
    WAIFU2X(4, 2, 1, 0, "Waifu2x · 2x · Denoise 1x"),
    WAIFU2X_FAST(5, 2, 1, 0, "Waifu2x Fast · 2x · Denoise 1x"),
    W2XEX_UNIVERSAL_FAST(6, 2, 0, 0, "W2xEX Universal Fast · 2x"),
    W2XEX_OMNI_MINI(8, 2, 0, 0, "W2xEX Omni Mini V2 · 2x"),
    W2XEX_PHOTO_SMALL(9, 2, 0, 0, "W2xEX Photo Small · 2x"),
    ANIMEJANAI_ULTRACOMPACT(16, 2, 0, 0, "AnimeJaNai v2 UltraCompact · 2x"),
    SUDO_ULTRACOMPACT(18, 2, 0, 0, "sudo UltraCompact · 2x"),
    SPAN_NOMOSUNI_PHOTO(19, 2, 0, 0, "SPAN NomosUni Photo · 2x"),
}

/**
 * Best built-in method for colored webtoons: Real-ESRGAN animevideov3 keeps flat colors and
 * line work crisp without the waxy smoothing Real-CUGAN can add to color gradients.
 */
internal val COLOR_WEBTOON_METHOD = UpscaleMethod.REAL_ESRGAN_ANIME

/**
 * Best built-in method for black-and-white manga: Real-CUGAN Pro is the highest-quality
 * Real-CUGAN variant for ink line art and screentones, and Conservative denoise keeps fine
 * detail instead of flattening it.
 */
internal val MONOCHROME_MANGA_METHOD = UpscaleMethod.REALCUGAN_PRO_CONSERVATIVE

/**
 * Picks the recommendation for a manga from its category names. Webtoon categories get the
 * colored recommendation, manga categories the black-and-white one; anything else defaults to
 * the black-and-white manga method, which also handles color art reasonably well.
 */
internal fun recommendedUpscaleMethod(categoryNames: Collection<String>): UpscaleMethod {
    val names = categoryNames.map { it.trim().lowercase() }
    return when {
        names.any { "webtoon" in it } -> COLOR_WEBTOON_METHOD
        names.any { "manga" in it } -> MONOCHROME_MANGA_METHOD
        else -> MONOCHROME_MANGA_METHOD
    }
}
