// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.codec

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptCodecTest {
    private val codec = PacketCodec()

    private fun roundTrip(m: ReceiptMessage, c: PacketCodec = codec): ReceiptMessage =
        ((c.decode(c.encode(m)) as DecodeResult.Ok).message) as ReceiptMessage

    private fun error(bytes: ByteArray): String = (codec.decode(bytes) as DecodeResult.Error).reason

    @Test
    fun shortIdIsTheFirstFourBytesOfSha256() {
        // sha256("ANDROID-589520ccfcd20f01-9-1-1") starts 54 74 ed 93.
        assertEquals(0x5474ed93, ReceiptMessage.shortId("ANDROID-589520ccfcd20f01-9-1-1"))
        // sha256("hello") starts 2c f2 4d ba.
        assertEquals(0x2cf24dba, ReceiptMessage.shortId("hello"))
    }

    @Test
    fun alertReceiptRoundTripAndSize() {
        val m = ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(ReceiptMessage.shortId("ANDROID-589520ccfcd20f01-9-1-1")), "BRAVO", 415_100_000, -713_200_000)
        val bytes = codec.encode(m)
        // header 2, kind 1, count 1, id 4, position 8, callsign 1 + 5
        assertEquals(22, bytes.size)
        assertEquals(Wire.TYPE_RECEIPT, bytes[1].toInt())
        assertEquals(0x31, bytes[2].toInt()) // kind 1, position and callsign present
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun chatReceiptRoundTripAndSize() {
        val one = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(123456789))
        assertEquals(8, codec.encode(one).size)
        assertEquals(one, roundTrip(one))
        val full = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, List(ReceiptMessage.MAX_IDS) { it * 7919 - 50_000 })
        assertEquals(4 + 4 * 16, codec.encode(full).size)
        assertEquals(full, roundTrip(full))
        // Negative and extreme ids survive.
        val edge = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(Int.MIN_VALUE, -1, 0, Int.MAX_VALUE))
        assertEquals(edge, roundTrip(edge))
    }

    @Test
    fun emptyCallsignIsNotSent() {
        val m = ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(1), "")
        assertEquals(8, codec.encode(m).size)
        assertEquals(m.copy(callsign = null), roundTrip(m))
    }

    @Test
    fun encryptedReceiptHidesItsType() {
        val crypto = PacketCodec(PayloadCrypto.fromPassphrase("correct horse battery staple".toCharArray(), AeadAlgorithm.AES_GCM))
        val m = ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(42), "BRAVO", 1, 2)
        val bytes = crypto.encode(m)
        assertEquals(Wire.FLAG_ENCRYPTED, bytes[1].toInt() and 0xFF)
        // 22 bytes clear, plus the type byte, nonce and tag, plus nothing else: no chat-style reserve.
        assertEquals(22 + 1 + 28, bytes.size)
        assertEquals(m, roundTrip(m, crypto))
        assertTrue(codec.decode(bytes) is DecodeResult.Error)
    }

    @Test
    fun refusesToEncodeNoIdsOrTooMany() {
        for (n in listOf(0, ReceiptMessage.MAX_IDS + 1)) {
            try {
                codec.encode(ReceiptMessage(ReceiptKind.CHAT_DELIVERED, List(n) { it }))
                throw AssertionError("encoded $n ids")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun malformedReceiptsAreRejectedWithoutThrowing() {
        val h = byteArrayOf(0x54, 0x05)
        assertEquals("receipt with 0 ids", error(h + byteArrayOf(0x02, 0x00)))
        assertEquals("receipt with 17 ids", error(h + byteArrayOf(0x02, 17) + ByteArray(17 * 4)))
        assertEquals("unknown receipt kind 0", error(h + byteArrayOf(0x00, 0x01, 1, 2, 3, 4)))
        assertEquals("unknown receipt kind 15", error(h + byteArrayOf(0x0F, 0x01, 1, 2, 3, 4)))
        assertEquals("truncated", error(h + byteArrayOf(0x02, 0x02, 1, 2, 3, 4, 5)))
        // Position flag set but the position is missing or out of range.
        assertEquals("truncated", error(h + byteArrayOf(0x11, 0x01, 1, 2, 3, 4, 0, 0)))
        val badLat = h + byteArrayOf(0x11, 0x01, 1, 2, 3, 4) + byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F, 0, 0, 0, 0)
        assertEquals("latitude out of range", error(badLat))
        // Callsign flag set, length over the cap.
        assertEquals("string too long", error(h + byteArrayOf(0x21, 0x01, 1, 2, 3, 4, 21) + ByteArray(21) { 'A'.code.toByte() }))
        // Every prefix of a valid receipt is rejected, never thrown.
        val good = codec.encode(ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(7, 8), "BRAVO", 1, 2))
        for (n in 3 until good.size) assertTrue("prefix $n", codec.decode(good.copyOf(n)) is DecodeResult.Error)
    }

    @Test
    fun reservedBitsAndTrailingExtensionAreTolerated() {
        // Bits 7-6 of byte 0 are reserved: ignored on receive.
        val bytes = byteArrayOf(0x54, 0x05, (0xC0 or 0x02).toByte(), 0x01, 0, 0, 0, 9)
        assertEquals(ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(9)), (codec.decode(bytes) as DecodeResult.Ok).message)
        // An extension byte after the body is read like for every other type (a relayed one is dropped by the gateway).
        val relayed = codec.decode(bytes + byteArrayOf(0x11, 0, 5)) as DecodeResult.Ok
        assertEquals(1, relayed.hops)
        assertArrayEquals(bytes, codec.encode(ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(9))).also { it[2] = (it[2].toInt() or 0xC0).toByte() })
    }
}
