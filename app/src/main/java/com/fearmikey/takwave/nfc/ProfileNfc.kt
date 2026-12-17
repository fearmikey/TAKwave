// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.nfc

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Bundle
import android.util.Log
import com.fearmikey.takwave.core.nfc.NdefUri
import com.fearmikey.takwave.core.nfc.Type4Reader
import com.fearmikey.takwave.core.nfc.Type4Tag

/**
 * Sharing a team profile by NFC: this phone acts as an NFC Forum Type 4 tag holding one NDEF
 * record, the profile's takwave:// link, through Host Card Emulation. The service is disabled
 * in the manifest and only enabled while the "Share by NFC" screen is open, for that one
 * profile, so the phone never answers NFC readers otherwise. See docs/DECISIONS.md 183-185.
 */
object ProfileHce {
    @Volatile
    private var tag: Type4Tag? = null

    /** The tag being served, or null when sharing is off. */
    internal val current: Type4Tag? get() = tag

    private fun component(context: Context) = ComponentName(context, ProfileHceService::class.java)

    /** Starts answering readers with [link]. Call when the share screen opens. */
    fun start(context: Context, link: String) {
        tag = Type4Tag(NdefUri.message(link))
        setEnabled(context, true)
    }

    /** Stops answering readers and disables the service. Call when the share screen closes. */
    fun stop(context: Context) {
        tag = null
        setEnabled(context, false)
    }

    private fun setEnabled(context: Context, enabled: Boolean) {
        try {
            context.packageManager.setComponentEnabledSetting(
                component(context),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not ${if (enabled) "enable" else "disable"} NFC sharing", e)
        }
    }

    /** True when the service is enabled right now (for tests on a device). */
    fun isEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(component(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
}

/** Host Card Emulation endpoint for [ProfileHce]; answers nothing useful unless a share is open. */
class ProfileHceService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray =
        ProfileHce.current?.process(commandApdu) ?: Type4Tag.SW_FILE_NOT_FOUND

    override fun onDeactivated(reason: Int) {
        ProfileHce.current?.reset()
    }
}

/** What this phone's NFC can do for team profiles. */
object NfcSupport {
    fun adapter(context: Context): NfcAdapter? = try {
        NfcAdapter.getDefaultAdapter(context)
    } catch (_: Exception) {
        null
    }

    /** Can read tags (and phones sharing by NFC). */
    fun canRead(context: Context): Boolean = adapter(context) != null

    /** Can act as a tag (Host Card Emulation). */
    fun canShare(context: Context): Boolean =
        adapter(context) != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)

    fun isOn(context: Context): Boolean = adapter(context)?.isEnabled == true

    private const val READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
        NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V

    /** Turns on reader mode for [activity] (it must be resumed); [onTag] runs on a binder thread. */
    fun enableReader(activity: Activity, onTag: (Tag) -> Unit) {
        try {
            adapter(activity)?.enableReaderMode(activity, { tag -> onTag(tag) }, READER_FLAGS, null)
        } catch (e: Exception) {
            Log.w(TAG, "reader mode failed", e)
        }
    }

    fun disableReader(activity: Activity) {
        try {
            adapter(activity)?.disableReaderMode(activity)
        } catch (_: Exception) {
        }
    }
}

/** Reading and writing a profile link on a tag. Blocking I/O: call from the reader callback's thread. */
object NfcProfileTags {
    /** The first URI on the tag (or phone sharing by NFC), or null. */
    fun readLink(tag: Tag): String? {
        Ndef.get(tag)?.let { ndef ->
            try {
                ndef.connect()
                val message = ndef.ndefMessage ?: ndef.cachedNdefMessage
                return message?.records?.firstNotNullOfOrNull { it.toUri()?.toString() }
            } catch (e: Exception) {
                Log.w(TAG, "NDEF read failed", e)
            } finally {
                runCatching { ndef.close() }
            }
        }
        // A phone emulating a tag is sometimes offered only as IsoDep: run the Type 4 exchange ourselves.
        IsoDep.get(tag)?.let { iso ->
            try {
                iso.connect()
                iso.timeout = 2000
                return Type4Reader.readNdef { iso.transceive(it) }?.let { NdefUri.parseUri(it) }
            } catch (e: Exception) {
                Log.w(TAG, "IsoDep read failed", e)
            } finally {
                runCatching { iso.close() }
            }
        }
        return null
    }

    /** Writes [link] as the only record on a blank or rewritable tag; returns a message for the operator. */
    fun writeLink(tag: Tag, link: String): String {
        val message = NdefMessage(NdefRecord.createUri(link))
        val size = message.byteArrayLength
        try {
            Ndef.get(tag)?.let { ndef ->
                ndef.use {
                    it.connect()
                    if (!it.isWritable) return "This tag is locked (read-only). Use a blank tag."
                    if (size > it.maxSize) return "This tag holds ${it.maxSize} bytes; the profile needs $size. Use a larger tag (for example NTAG215 or NTAG216)."
                    it.writeNdefMessage(message)
                }
                return "Written ($size bytes). Tapping the tag with a phone opens this profile in TAKwave for review."
            }
            NdefFormatable.get(tag)?.let { f ->
                f.use {
                    it.connect()
                    it.format(message)
                }
                return "Written ($size bytes). Tapping the tag with a phone opens this profile in TAKwave for review."
            }
        } catch (e: Exception) {
            return "Could not write the tag (${e.message ?: e.javaClass.simpleName}). Hold it still and try again."
        }
        return "This tag cannot hold NDEF data. Use an NFC Forum tag such as an NTAG sticker."
    }
}

private const val TAG = "TAKwave"
