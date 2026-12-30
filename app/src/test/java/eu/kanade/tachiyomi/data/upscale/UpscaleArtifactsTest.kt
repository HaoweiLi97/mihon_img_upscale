package eu.kanade.tachiyomi.data.upscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpscaleArtifactsTest {

    @Test
    fun `maps page extensions to output formats`() {
        assertEquals(UpscaleImageFormat.JPEG, upscaleImageFormatFor("001.jpg"))
        assertEquals(UpscaleImageFormat.JPEG, upscaleImageFormatFor("001.JPEG"))
        assertEquals(UpscaleImageFormat.PNG, upscaleImageFormatFor("001.png"))
        assertEquals(UpscaleImageFormat.WEBP, upscaleImageFormatFor("001.webp"))
        assertNull(upscaleImageFormatFor("001.gif"))
        assertNull(upscaleImageFormatFor("001.avif"))
        assertNull(upscaleImageFormatFor("mihon-upscale.json"))
        assertNull(upscaleImageFormatFor("no-extension"))
    }

    @Test
    fun `source images are only the formats that can be re-encoded`() {
        assertTrue(isUpscaleSourceImage("001.webp"))
        assertTrue(isUpscaleSourceImage("page-02.png"))
        assertFalse(isUpscaleSourceImage("mihon-upscale.json"))
        assertFalse(isUpscaleSourceImage("001.tmp"))
    }

    @Test
    fun `skip limit applies to either dimension when enabled`() {
        assertFalse(exceedsUpscaleSkipLimit(2000, 3000, 0, 0))
        assertFalse(exceedsUpscaleSkipLimit(2000, 3000, 3000, 5000))
        assertTrue(exceedsUpscaleSkipLimit(3001, 500, 3000, 5000))
        assertTrue(exceedsUpscaleSkipLimit(100, 5001, 3000, 5000))
        assertFalse(exceedsUpscaleSkipLimit(3001, 500, 0, 5000))
        assertTrue(exceedsUpscaleSkipLimit(100, 5001, 0, 5000))
    }

    @Test
    fun `prescale size only shrinks images above the processing limit`() {
        assertNull(upscalePrescaleSize(1000, 2000, 0, 0))
        assertNull(upscalePrescaleSize(1000, 2000, 4000, 4000))
        assertNull(upscalePrescaleSize(1000, 2000, 1000, 2000))

        assertEquals(500 to 1000, upscalePrescaleSize(1000, 2000, 500, 0))
        assertEquals(250 to 500, upscalePrescaleSize(1000, 2000, 0, 500))
        assertEquals(500 to 1000, upscalePrescaleSize(1000, 2000, 500, 5000))
        // Width ratio wins when it is the tighter limit, rounded and clamped to at least 1px.
        assertEquals(500 to 1000, upscalePrescaleSize(1001, 2002, 500, 5000))
        assertEquals(1 to 2, upscalePrescaleSize(1000, 2000, 1, 4000))
    }

    @Test
    fun `batch prescale keeps long pages at source resolution unless output is too large`() {
        // Normal pages and long webtoon strips stay at source resolution.
        assertNull(batchPrescaleSize(968, 1390, 2))
        assertNull(batchPrescaleSize(900, 5000, 2))

        // Only pages above the 32 MP output cap are prescaled, and still end up larger than source.
        val prescaled = batchPrescaleSize(900, 13000, 2)
        assertTrue(prescaled != null)
        val (width, height) = prescaled!!
        assertTrue(width < 900 && height < 13000)
        assertTrue(width.toLong() * height * 4 <= MAX_BATCH_OUTPUT_PIXELS + 4 * maxOf(width, height))
        assertTrue(width * 2 > 900 && height * 2 > 13000)
    }

    @Test
    fun `batch prescale caps tall webtoon pages at the WebP dimension limit`() {
        val (width, height) = batchPrescaleSize(720, 13105, 2)!!
        assertEquals(450 to 8191, width to height)
        assertTrue(width * 2 <= MAX_BATCH_OUTPUT_DIMENSION && height * 2 <= MAX_BATCH_OUTPUT_DIMENSION)
        assertTrue(width * 2 > 720 && height * 2 > 13105)

        val (width4, height4) = batchPrescaleSize(720, 13105, 4)!!
        assertTrue(width4 * 4 <= MAX_BATCH_OUTPUT_DIMENSION && height4 * 4 <= MAX_BATCH_OUTPUT_DIMENSION)
        assertTrue(width4 * 4 > 720 && height4 * 4 > 13105)
    }
}
