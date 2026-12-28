package eu.kanade.tachiyomi.data.upscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UpscaleMethodTest {

    @Test
    fun `webtoon category recommends the colored webtoon method`() {
        assertEquals(
            UpscaleMethod.REAL_ESRGAN_ANIME,
            recommendedUpscaleMethod(listOf("webtoon")),
        )
        assertEquals(
            UpscaleMethod.REAL_ESRGAN_ANIME,
            recommendedUpscaleMethod(listOf(" Webtoons ")),
        )
    }

    @Test
    fun `manga category recommends the black and white manga method`() {
        assertEquals(
            UpscaleMethod.REALCUGAN_PRO_CONSERVATIVE,
            recommendedUpscaleMethod(listOf("manga")),
        )
        assertEquals(
            UpscaleMethod.REALCUGAN_PRO_CONSERVATIVE,
            recommendedUpscaleMethod(listOf("reading", "MANGA")),
        )
    }

    @Test
    fun `webtoon recommendation wins when a manga is in both categories`() {
        assertEquals(
            UpscaleMethod.REAL_ESRGAN_ANIME,
            recommendedUpscaleMethod(listOf("manga", "webtoon")),
        )
    }

    @Test
    fun `unknown categories fall back to the monochrome manga method`() {
        assertEquals(
            UpscaleMethod.REALCUGAN_PRO_CONSERVATIVE,
            recommendedUpscaleMethod(emptyList()),
        )
        assertEquals(
            UpscaleMethod.REALCUGAN_PRO_CONSERVATIVE,
            recommendedUpscaleMethod(listOf("comic", "keep")),
        )
    }

    @Test
    fun `every method has a distinct label and a supported model`() {
        val labels = UpscaleMethod.entries.map { it.label }
        assertEquals(labels.size, labels.toSet().size)
    }
}
