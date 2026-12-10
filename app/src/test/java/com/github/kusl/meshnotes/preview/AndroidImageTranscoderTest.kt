package com.github.kusl.meshnotes.preview

import android.app.Application
import android.graphics.Bitmap
import com.github.kusl.meshnotes.core.ImageException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real decoding and WebP encoding, through Robolectric's native graphics. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidImageTranscoderTest {
    private val transcoder = AndroidImageTranscoder()

    private fun png(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) row[x] = (0xFF shl 24) or ((x * 255 / width) shl 16) or ((y * 255 / height) shl 8) or 0x80
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    /** A PNG that only has a header, claiming [width] x [height]: a decompression bomb's calling card. */
    private fun pngHeader(width: Int, height: Int): ByteArray {
        val ihdr = ByteBuffer.allocate(17).put("IHDR".encodeToByteArray()).putInt(width).putInt(height)
            .put(8).put(6).put(0).put(0).put(0).array()
        val crc = CRC32().apply { update(ihdr) }.value.toInt()
        return byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + ByteBuffer.allocate(4).putInt(13).array() + ihdr + ByteBuffer.allocate(4).putInt(crc).array()
    }

    private fun refused(bytes: ByteArray) {
        try {
            transcoder.transcode(bytes)
            fail("Expected the image to be refused")
        } catch (_: ImageException) {
        }
    }

    @Test
    fun `a big picture becomes a small WebP 400 px wide`() {
        val thumb = transcoder.transcode(png(1_600, 900))
        assertEquals(400, thumb.width)
        assertEquals(225, thumb.height)
        assertTrue("${thumb.webp.size} bytes", thumb.webp.size <= 30 * 1024)
        assertEquals("RIFF", thumb.webp.copyOfRange(0, 4).decodeToString())
        assertEquals("WEBP", thumb.webp.copyOfRange(8, 12).decodeToString())
        assertTrue(transcoder.isDecodable(thumb.webp))
    }

    @Test
    fun `small pictures aren't enlarged and tall ones are cropped`() {
        val small = transcoder.transcode(png(200, 100))
        assertEquals(200, small.width)
        val tall = transcoder.transcode(png(400, 3_000))
        assertTrue(tall.height <= 800)
    }

    @Test
    fun `garbage, pixel bombs and extreme sides are refused before pixels are decoded`() {
        refused("not an image at all".encodeToByteArray())
        refused(pngHeader(20_000, 20_000))
        refused(pngHeader(7_000, 7_000)) // 49 MP
        refused(png(9_000, 4))
        assertFalse(transcoder.isDecodable("<html></html>".encodeToByteArray()))
    }
}
