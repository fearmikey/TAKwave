// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.nfc

/**
 * A single NDEF URI record (NFC Forum URI RTD), the form a takwave:// team profile link takes on
 * an NFC tag or on a phone emulating one. Pure, so the bytes are unit-tested.
 */
object NdefUri {
    private const val TNF_WELL_KNOWN = 0x01
    private const val MB = 0x80
    private const val ME = 0x40
    private const val CF = 0x20
    private const val SR = 0x10
    private const val IL = 0x08

    /** URI identifier codes 0x00-0x23 from the URI RTD; code 0 means no prefix. */
    private val PREFIXES = listOf(
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:", "ftp://anonymous:anonymous@",
        "ftp://ftp.", "ftps://", "sftp://", "smb://", "nfs://", "ftp://", "dav://", "news:", "telnet://", "imap:",
        "rtsp://", "urn:", "pop:", "sip:", "sips:", "tftp:", "btspp://", "btl2cap://", "btgoep://", "tcpobex://",
        "irdaobex://", "file://", "urn:epc:id:", "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:", "urn:nfc:",
    )

    /** An NDEF message holding one URI record with [uri] written out in full (prefix code 0). */
    fun message(uri: String): ByteArray {
        val payload = byteArrayOf(0) + uri.toByteArray(Charsets.UTF_8)
        val type = 'U'.code.toByte()
        return if (payload.size < 256) {
            byteArrayOf((MB or ME or SR or TNF_WELL_KNOWN).toByte(), 1, payload.size.toByte(), type) + payload
        } else {
            val n = payload.size
            byteArrayOf(
                (MB or ME or TNF_WELL_KNOWN).toByte(), 1,
                (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte(), type,
            ) + payload
        }
    }

    /** The first URI record's URI in an NDEF [message], or null when there is none or the bytes are malformed. */
    fun parseUri(message: ByteArray): String? {
        var i = 0
        while (i < message.size) {
            val h = message[i].toInt() and 0xFF
            if (h and CF != 0) return null
            val tnf = h and 0x07
            var p = i + 1
            if (p >= message.size) return null
            val typeLen = message[p++].toInt() and 0xFF
            val payloadLen: Long
            if (h and SR != 0) {
                if (p >= message.size) return null
                payloadLen = (message[p++].toInt() and 0xFF).toLong()
            } else {
                if (p + 4 > message.size) return null
                payloadLen = ((message[p].toLong() and 0xFF) shl 24) or ((message[p + 1].toLong() and 0xFF) shl 16) or
                    ((message[p + 2].toLong() and 0xFF) shl 8) or (message[p + 3].toLong() and 0xFF)
                p += 4
            }
            var idLen = 0
            if (h and IL != 0) {
                if (p >= message.size) return null
                idLen = message[p++].toInt() and 0xFF
            }
            val typeStart = p
            val payloadStart = typeStart.toLong() + typeLen + idLen
            val end = payloadStart + payloadLen
            if (end > message.size) return null
            if (tnf == TNF_WELL_KNOWN && typeLen == 1 && message[typeStart] == 'U'.code.toByte() && payloadLen >= 1) {
                val ps = payloadStart.toInt()
                val prefix = PREFIXES.getOrElse(message[ps].toInt() and 0xFF) { "" }
                return prefix + String(message, ps + 1, (payloadLen - 1).toInt(), Charsets.UTF_8)
            }
            if (h and ME != 0) return null
            i = end.toInt()
        }
        return null
    }
}

/**
 * NFC Forum Type 4 Tag emulation (version 2.0) serving one read-only NDEF message, for Host
 * Card Emulation: [process] answers each command APDU a reader sends. It knows only the NDEF
 * application (AID D2760000850101), the capability container (file E103) and the NDEF file
 * (E104), so a reader can do nothing but read that one message.
 */
class Type4Tag(ndefMessage: ByteArray) {
    private val ndefFile: ByteArray
    private val ccFile: ByteArray

    init {
        require(ndefMessage.size <= MAX_NDEF_SIZE) { "NDEF message too large" }
        ndefFile = byteArrayOf((ndefMessage.size ushr 8).toByte(), ndefMessage.size.toByte()) + ndefMessage
        val fileSize = ndefFile.size
        ccFile = byteArrayOf(
            0x00, 0x0F, // CCLEN
            0x20, // mapping version 2.0
            (MAX_LE ushr 8).toByte(), MAX_LE.toByte(), // MLe
            (MAX_LC ushr 8).toByte(), MAX_LC.toByte(), // MLc
            0x04, 0x06, // NDEF File Control TLV
            0xE1.toByte(), 0x04, // NDEF file id
            (fileSize ushr 8).toByte(), fileSize.toByte(), // maximum NDEF file size
            0x00, // read access: granted
            0xFF.toByte(), // write access: none (read-only)
        )
    }

    private enum class File { NONE, CC, NDEF }

    private var appSelected = false
    private var file = File.NONE

    /** Forgets the selection, as when the reader goes away (HostApduService.onDeactivated). */
    @Synchronized
    fun reset() {
        appSelected = false
        file = File.NONE
    }

    @Synchronized
    fun process(apdu: ByteArray): ByteArray {
        if (apdu.size < 4) return SW_WRONG_LENGTH
        if (apdu[0].toInt() != 0x00) return SW_CLA_NOT_SUPPORTED
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF
        return when (apdu[1].toInt() and 0xFF) {
            INS_SELECT -> select(apdu, p1)
            INS_READ_BINARY -> readBinary(apdu, p1, p2)
            INS_UPDATE_BINARY -> SW_CONDITIONS_NOT_SATISFIED
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    private fun select(apdu: ByteArray, p1: Int): ByteArray {
        if (apdu.size < 5) return SW_WRONG_LENGTH
        val lc = apdu[4].toInt() and 0xFF
        if (apdu.size < 5 + lc) return SW_WRONG_LENGTH
        val data = apdu.copyOfRange(5, 5 + lc)
        return when (p1) {
            0x04 -> if (data.contentEquals(AID)) {
                appSelected = true
                file = File.NONE
                SW_OK
            } else {
                reset()
                SW_FILE_NOT_FOUND
            }
            0x00 -> {
                if (!appSelected) return SW_FILE_NOT_FOUND
                if (lc != 2) return SW_WRONG_LENGTH
                val id = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                file = when (id) {
                    CC_FILE_ID -> File.CC
                    NDEF_FILE_ID -> File.NDEF
                    else -> return SW_FILE_NOT_FOUND
                }
                SW_OK
            }
            else -> SW_WRONG_P1P2
        }
    }

    private fun readBinary(apdu: ByteArray, p1: Int, p2: Int): ByteArray {
        if (apdu.size != 5) return SW_WRONG_LENGTH
        val data = when (file) {
            File.CC -> ccFile
            File.NDEF -> ndefFile
            File.NONE -> return SW_COMMAND_NOT_ALLOWED
        }
        val offset = (p1 shl 8) or p2
        if (p1 and 0x80 != 0 || offset >= data.size) return SW_WRONG_P1P2
        val le = (apdu[4].toInt() and 0xFF).let { if (it == 0) 256 else it }
        val n = minOf(le, MAX_LE, data.size - offset)
        return data.copyOfRange(offset, offset + n) + SW_OK
    }

    companion object {
        /** NDEF Tag Application AID. */
        val AID = byteArrayOf(0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01)
        const val AID_HEX = "D2760000850101"
        const val CC_FILE_ID = 0xE103
        const val NDEF_FILE_ID = 0xE104
        /** Most data bytes answered per READ BINARY (the CC's MLe), and accepted per command (MLc). */
        const val MAX_LE = 0xF0
        const val MAX_LC = 0xF0
        /** NLEN is two bytes and the file size must stay below 0x8000. */
        const val MAX_NDEF_SIZE = 0x7FFD

        private const val INS_SELECT = 0xA4
        private const val INS_READ_BINARY = 0xB0
        private const val INS_UPDATE_BINARY = 0xD6

        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        val SW_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
        val SW_CONDITIONS_NOT_SATISFIED = byteArrayOf(0x69, 0x85.toByte())
        val SW_COMMAND_NOT_ALLOWED = byteArrayOf(0x69, 0x86.toByte())
        val SW_FILE_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        val SW_WRONG_P1P2 = byteArrayOf(0x6B, 0x00)
        val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D, 0x00)
        val SW_CLA_NOT_SUPPORTED = byteArrayOf(0x6E, 0x00)
    }
}

/**
 * The reader side of the Type 4 Tag exchange: selects the NDEF application, reads the
 * capability container, then the NDEF file in chunks. Used when Android does not offer the
 * tag as Ndef, and by the tests to drive [Type4Tag] end to end.
 */
object Type4Reader {
    /** The NDEF message, or null on any error status, malformed CC or impossible length. */
    fun readNdef(transceive: (ByteArray) -> ByteArray): ByteArray? = try {
        read(transceive)
    } catch (_: Exception) {
        null
    }

    private fun ok(r: ByteArray) = r.size >= 2 && r[r.size - 2] == 0x90.toByte() && r[r.size - 1].toInt() == 0x00

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

    private fun readBinary(transceive: (ByteArray) -> ByteArray, offset: Int, le: Int): ByteArray? {
        val r = transceive(byteArrayOf(0x00, 0xB0.toByte(), (offset ushr 8).toByte(), offset.toByte(), le.toByte()))
        if (!ok(r) || r.size <= 2) return null
        return r.copyOf(r.size - 2)
    }

    private fun read(transceive: (ByteArray) -> ByteArray): ByteArray? {
        if (!ok(transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07) + Type4Tag.AID + byteArrayOf(0x00)))) return null
        if (!ok(transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03)))) return null
        val cc = readBinary(transceive, 0, 15) ?: return null
        if (cc.size < 15 || cc[7].toInt() != 0x04 || cc[8].toInt() < 6) return null
        val mle = u16(cc, 3).coerceIn(1, 0xFF)
        val fileId = u16(cc, 9)
        val maxFile = u16(cc, 11)
        if (cc[13].toInt() != 0x00) return null // not readable
        val select = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, (fileId ushr 8).toByte(), fileId.toByte())
        if (!ok(transceive(select))) return null
        val nlenBytes = readBinary(transceive, 0, 2) ?: return null
        if (nlenBytes.size < 2) return null
        val nlen = u16(nlenBytes, 0)
        if (nlen == 0 || nlen > maxFile - 2 || nlen > Type4Tag.MAX_NDEF_SIZE) return null
        val out = ByteArray(nlen)
        var got = 0
        while (got < nlen) {
            val chunk = readBinary(transceive, 2 + got, minOf(mle, nlen - got)) ?: return null
            val n = minOf(chunk.size, nlen - got)
            chunk.copyInto(out, got, 0, n)
            got += n
        }
        return out
    }
}
