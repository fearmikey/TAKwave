// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.qr

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * Reads a QR code from one camera frame's luminance (the Y plane of a YUV_420_888 image).
 * Only QR codes are looked for. Pure Java/Kotlin (ZXing core), so it is unit-tested with
 * codes ZXing itself generates; the camera code only copies the plane and calls [decode].
 */
object QrDecoder {
    /**
     * @param luminance one byte per pixel, rows [rowStride] bytes apart; the last row may end
     *   right after its pixels (camera planes often omit its padding)
     * @return the code's text, or null when no readable QR code is in the frame or the
     *   geometry does not fit the buffer
     */
    fun decode(luminance: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || rowStride < width) return null
        if (luminance.size.toLong() < (height - 1).toLong() * rowStride + width) return null
        // PlanarYUVLuminanceSource indexes rows by dataWidth; pad a short final row so it never reads past the end.
        val data = if (luminance.size >= rowStride * height) luminance else luminance.copyOf(rowStride * height)
        return try {
            val source = PlanarYUVLuminanceSource(data, rowStride, height, 0, 0, width, height, false)
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), HINTS).text
        } catch (_: ReaderException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private val HINTS = mapOf(DecodeHintType.CHARACTER_SET to "UTF-8")
}

/** What a scanned code means for the team profile import. */
sealed interface ScanResult {
    /** A takwave:// link; it goes to the same review dialog as a pasted link, which validates it. */
    data class Profile(val link: String) : ScanResult

    /** Anything else, with a short printable preview for the error message. */
    data class NotTakwave(val preview: String) : ScanResult

    companion object {
        const val SCHEME = "takwave://"
        const val PREVIEW_LENGTH = 60

        fun of(text: String): ScanResult {
            val t = text.trim()
            if (t.startsWith(SCHEME, ignoreCase = true)) return Profile(t)
            val printable = t.map { if (it.isISOControl()) ' ' else it }.joinToString("")
            val preview = if (printable.length > PREVIEW_LENGTH) printable.take(PREVIEW_LENGTH) + "…" else printable
            return NotTakwave(preview)
        }
    }
}
