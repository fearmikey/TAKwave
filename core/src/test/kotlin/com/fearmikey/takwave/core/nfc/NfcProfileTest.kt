// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.nfc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcProfileTest {
    private val link = "takwave://profile?v=1&n=Team%20A&pli=60,15,50,30&csma=63,100&fx25=1"

    private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun sw(r: ByteArray) = "%02X%02X".format(r[r.size - 2], r[r.size - 1])

    private val selectApp = hex("00 A4 04 00 07 D2760000850101 00")
    private val selectCc = hex("00 A4 00 0C 02 E103")
    private val selectNdef = hex("00 A4 00 0C 02 E104")
    private fun read(offset: Int, le: Int) = byteArrayOf(0x00, 0xB0.toByte(), (offset shr 8).toByte(), offset.toByte(), le.toByte())

    // ---- NDEF URI record ----

    @Test
    fun shortUriRecordHasTheStandardLayout() {
        val m = NdefUri.message("takwave://p")
        // MB|ME|SR, TNF well-known; type length 1; payload length; type 'U'; prefix 0 (none); the URI.
        assertArrayEquals(byteArrayOf(0xD1.toByte(), 1, 12, 'U'.code.toByte(), 0) + "takwave://p".toByteArray(), m)
        assertEquals("takwave://p", NdefUri.parseUri(m))
    }

    @Test
    fun longLinksUseALongRecordAndRoundTrip() {
        val long = "takwave://profile?v=1&n=" + "x".repeat(1900)
        val m = NdefUri.message(long)
        assertEquals(0xC1, m[0].toInt() and 0xFF) // no SR flag
        assertEquals(long.length + 1, ((m[2].toInt() and 0xFF) shl 24) or ((m[3].toInt() and 0xFF) shl 16) or ((m[4].toInt() and 0xFF) shl 8) or (m[5].toInt() and 0xFF))
        assertEquals(long, NdefUri.parseUri(m))
    }

    @Test
    fun parsesUriPrefixesAndRejectsOtherRecords() {
        val https = byteArrayOf(0xD1.toByte(), 1, 12, 'U'.code.toByte(), 0x04) + "example.com".toByteArray()
        assertEquals("https://example.com", NdefUri.parseUri(https))
        val text = byteArrayOf(0xD1.toByte(), 1, 3, 'T'.code.toByte(), 0x02, 'e'.code.toByte(), 'n'.code.toByte())
        assertNull(NdefUri.parseUri(text))
        assertNull(NdefUri.parseUri(ByteArray(0)))
        assertNull(NdefUri.parseUri(byteArrayOf(0xD1.toByte(), 1, 50, 'U'.code.toByte(), 0))) // payload runs past the end
        assertNull(NdefUri.parseUri(byteArrayOf(0xC1.toByte(), 1, 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 'U'.code.toByte())))
    }

    // ---- Type 4 Tag emulation, driven by APDUs ----

    @Test
    fun aReaderGetsTheProfileLinkThroughTheFullType4Exchange() {
        val tag = Type4Tag(NdefUri.message(link))
        val log = ArrayList<Pair<String, String>>()
        val msg = Type4Reader.readNdef { apdu ->
            tag.process(apdu).also { log += apdu.joinToString("") { "%02X".format(it) } to sw(it) }
        }
        assertEquals(link, NdefUri.parseUri(msg!!))
        // NFC Forum Type 4 Tag order: select the NDEF application, read the CC, select and read the NDEF file.
        val commands = log.map { it.first }
        assertEquals("00A4040007D276000085010100", commands[0])
        assertEquals("00A4000C02E103", commands[1])
        assertEquals("00B000000F", commands[2])
        assertEquals("00A4000C02E104", commands[3])
        assertEquals("00B0000002", commands[4])
        assertTrue(commands.drop(5).all { it.startsWith("00B0") })
        assertTrue(log.toString(), log.all { it.second == "9000" })
    }

    @Test
    fun aLongProfileIsReadInSeveralChunks() {
        val long = "takwave://profile?v=1&n=" + "y".repeat(2000)
        val tag = Type4Tag(NdefUri.message(long))
        var reads = 0
        val msg = Type4Reader.readNdef { apdu ->
            if (apdu.size >= 2 && apdu[1] == 0xB0.toByte()) reads++
            tag.process(apdu)
        }
        assertEquals(long, NdefUri.parseUri(msg!!))
        assertTrue("reads=$reads", reads >= 2 + 2000 / Type4Tag.MAX_LE)
    }

    @Test
    fun capabilityContainerDescribesAReadOnlyNdefFile() {
        val message = NdefUri.message(link)
        val tag = Type4Tag(message)
        assertEquals("9000", sw(tag.process(selectApp)))
        assertEquals("9000", sw(tag.process(selectCc)))
        val cc = tag.process(read(0, 15))
        assertEquals("9000", sw(cc))
        val fileSize = message.size + 2
        val expected = hex("000F 20 00F0 00F0 04 06 E104") + byteArrayOf((fileSize shr 8).toByte(), fileSize.toByte(), 0x00, 0xFF.toByte())
        assertArrayEquals(expected, cc.copyOf(15))
        assertEquals("9000", sw(tag.process(selectNdef)))
        val nlen = tag.process(read(0, 2))
        assertEquals(message.size, ((nlen[0].toInt() and 0xFF) shl 8) or (nlen[1].toInt() and 0xFF))
    }

    @Test
    fun selectWithoutTrailingLeAndP2ZeroAlsoWork() {
        val tag = Type4Tag(NdefUri.message(link))
        assertEquals("9000", sw(tag.process(hex("00 A4 04 00 07 D2760000850101"))))
        assertEquals("9000", sw(tag.process(hex("00 A4 00 00 02 E104"))))
    }

    @Test
    fun refusesOutOfOrderBadAndWriteCommands() {
        val tag = Type4Tag(NdefUri.message(link))
        assertEquals("6A82", sw(tag.process(selectCc))) // application not selected yet
        assertEquals("6986", sw(tag.process(read(0, 2)))) // no file selected
        assertEquals("6A82", sw(tag.process(hex("00 A4 04 00 07 A0000000031010 00")))) // other AID (a payment app)
        assertEquals("9000", sw(tag.process(selectApp)))
        assertEquals("6986", sw(tag.process(read(0, 2))))
        assertEquals("6A82", sw(tag.process(hex("00 A4 00 0C 02 E105"))))
        assertEquals("9000", sw(tag.process(selectNdef)))
        // Read-only: UPDATE BINARY is refused.
        assertEquals("6985", sw(tag.process(hex("00 D6 0000 02 0000"))))
        assertEquals("6D00", sw(tag.process(hex("00 CA 0000 00"))))
        assertEquals("6E00", sw(tag.process(hex("80 B0 0000 02"))))
        assertEquals("6700", sw(tag.process(hex("00 B0"))))
        assertEquals("6700", sw(tag.process(hex("00 A4 00 0C 05 E104"))))
        // Reading past the end of the file.
        val size = NdefUri.message(link).size + 2
        assertEquals("6B00", sw(tag.process(read(size, 1))))
        assertEquals("6B00", sw(tag.process(read(0x7FFF, 1))))
        // A read that runs over the end returns what is left.
        val tail = tag.process(read(size - 3, 0xF0))
        assertEquals("9000", sw(tail))
        assertEquals(3, tail.size - 2)
        // Le 0 means "up to the maximum", capped by the CC's MLe.
        assertEquals(minOf(Type4Tag.MAX_LE, size), tag.process(read(0, 0)).size - 2)
    }

    @Test
    fun resetForgetsTheSelection() {
        val tag = Type4Tag(NdefUri.message(link))
        tag.process(selectApp)
        tag.process(selectNdef)
        tag.reset()
        assertEquals("6986", sw(tag.process(read(0, 2))))
        assertEquals("6A82", sw(tag.process(selectNdef)))
    }

    @Test
    fun readerGivesUpOnErrorsAndBadLengths() {
        assertNull(Type4Reader.readNdef { hex("6A82") })
        assertNull(Type4Reader.readNdef { ByteArray(0) })
        // A tag whose NLEN claims more than its CC allows.
        val evil = Type4Tag(NdefUri.message(link))
        val msg = Type4Reader.readNdef { apdu ->
            val r = evil.process(apdu)
            if (apdu.size == 5 && apdu[1] == 0xB0.toByte() && apdu[3].toInt() == 0 && apdu[4].toInt() == 2 && r.size == 4) hex("7FFF 9000") else r
        }
        assertNull(msg)
    }

    @Test
    fun oversizedMessagesAreRefused() {
        val ok = runCatching { Type4Tag(ByteArray(Type4Tag.MAX_NDEF_SIZE)) }
        assertTrue(ok.isSuccess)
        assertTrue(runCatching { Type4Tag(ByteArray(Type4Tag.MAX_NDEF_SIZE + 1)) }.isFailure)
    }
}
