// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrScanTest {
    private val link = "takwave://profile?v=1&n=Team%20%26%20Co&pli=60,15,50,30&csma=63,100"

    /** Renders [text] as a QR code into a camera-like luminance plane: gray background, row padding, offset. */
    private fun frame(
        text: String,
        scale: Int = 4,
        offsetX: Int = 37,
        offsetY: Int = 21,
        width: Int = 640,
        height: Int = 480,
        rowStride: Int = 704,
        rotate90: Boolean = false,
    ): ByteArray {
        val m: BitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val data = ByteArray(rowStride * height) { 0xB0.toByte() } // light gray paper
        for (y in 0 until m.height * scale) {
            for (x in 0 until m.width * scale) {
                val mx = if (rotate90) y / scale else x / scale
                val my = if (rotate90) m.width - 1 - x / scale else y / scale
                val px = offsetX + x
                val py = offsetY + y
                if (px < width && py < height) data[py * rowStride + px] = if (m[mx, my]) 0x18 else 0xF0.toByte()
            }
        }
        return data
    }

    @Test
    fun decodesAQrCodeFromACameraLikeLuminancePlane() {
        assertEquals(link, QrDecoder.decode(frame(link), rowStride = 704, width = 640, height = 480))
    }

    @Test
    fun decodesARotatedCode() {
        assertEquals(link, QrDecoder.decode(frame(link, rotate90 = true), rowStride = 704, width = 640, height = 480))
    }

    @Test
    fun decodesUtf8Text() {
        val text = "takwave://profile?v=1&n=Équipe%E2%9C%93 ✓"
        assertEquals(text, QrDecoder.decode(frame(text), rowStride = 704, width = 640, height = 480))
    }

    @Test
    fun returnsNullWhenThereIsNoCode() {
        assertNull(QrDecoder.decode(ByteArray(704 * 480) { 0x80.toByte() }, rowStride = 704, width = 640, height = 480))
    }

    @Test
    fun aBufferWithoutTheLastRowsPaddingIsAccepted() {
        // Camera Y planes often end right after the last row's pixels, not after its padding.
        val full = frame(link)
        val trimmed = full.copyOf(704 * 479 + 640)
        assertEquals(link, QrDecoder.decode(trimmed, rowStride = 704, width = 640, height = 480))
    }

    @Test
    fun aTooSmallBufferOrBadGeometryIsRefusedNotCrashed() {
        assertNull(QrDecoder.decode(ByteArray(100), rowStride = 704, width = 640, height = 480))
        assertNull(QrDecoder.decode(ByteArray(704 * 480), rowStride = 600, width = 640, height = 480))
        assertNull(QrDecoder.decode(ByteArray(0), rowStride = 0, width = 0, height = 0))
    }

    @Test
    fun classifiesTakwaveLinksAndRejectsOtherContent() {
        assertEquals(ScanResult.Profile(link), ScanResult.of(link))
        assertEquals(ScanResult.Profile(link), ScanResult.of("  $link\n"))
        assertEquals(ScanResult.Profile("TAKWAVE://profile?v=1"), ScanResult.of("TAKWAVE://profile?v=1"))
        val other = ScanResult.of("https://example.com/some/very/long/path/that/goes/on/and/on/for/a/while")
        assertTrue(other is ScanResult.NotTakwave)
        other as ScanResult.NotTakwave
        assertTrue(other.preview, other.preview.length <= ScanResult.PREVIEW_LENGTH + 1)
        assertTrue(other.preview.startsWith("https://example.com"))
        assertTrue(ScanResult.of("WIFI:S:net;T:WPA;P:secret;;") is ScanResult.NotTakwave)
        assertEquals(ScanResult.NotTakwave(""), ScanResult.of("   "))
        // Control characters in the preview are not shown raw.
        assertEquals(ScanResult.NotTakwave("a b"), ScanResult.of("a\u0000b"))
    }
}
