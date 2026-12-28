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
}
