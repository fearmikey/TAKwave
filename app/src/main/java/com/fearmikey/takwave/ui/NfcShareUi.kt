// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.ui

import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.fearmikey.takwave.data.EncryptionMode
import com.fearmikey.takwave.nfc.NfcProfileTags
import com.fearmikey.takwave.nfc.NfcSupport
import com.fearmikey.takwave.nfc.ProfileHce

/**
 * Keeps NFC reader mode on while the calling screen is resumed and [active], so a phone sharing
 * its setup by NFC, or a tag, can be read. [onLink] gets the tag's first URI (or null) on the
 * main thread. Does nothing on phones without NFC.
 */
@Composable
internal fun NfcReaderEffect(active: Boolean, onLink: (String?) -> Unit) {
    val activity = LocalActivity.current ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    val callback by rememberUpdatedState(onLink)
    if (!remember { NfcSupport.canRead(activity) }) return
    DisposableEffect(lifecycleOwner, active) {
        val main = ContextCompat.getMainExecutor(activity)
        fun enable() = NfcSupport.enableReader(activity) { tag ->
            val link = NfcProfileTags.readLink(tag)
            main.execute { callback(link) }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (active) enable()
                Lifecycle.Event.ON_PAUSE -> NfcSupport.disableReader(activity)
                else -> {}
            }
        }
        if (active && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) enable()
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            NfcSupport.disableReader(activity)
        }
    }
}

/**
 * "Share by NFC": while open, this phone answers NFC readers as a tag holding [link] (and
 * nothing else); closing it turns that off. Can also write the link to a blank NFC tag.
 */
@Composable
internal fun NfcShareDialog(link: String, encryption: EncryptionMode, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var writeMode by remember { mutableStateOf(false) }
    var writeResult by remember { mutableStateOf<String?>(null) }
    // Only while this screen is in front. A lifecycle observer rather than composition state: a
    // stopped activity does not recompose, so the switch-off must not wait for the next frame.
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    // Re-read when the operator comes back from Android's NFC settings.
    val nfcOn = remember(lifecycleState) { NfcSupport.isOn(context) }

    // Phone-to-phone: emulate the tag only while this dialog is open and in front, and not writing a tag.
    DisposableEffect(link, writeMode, lifecycleOwner) {
        val app = context.applicationContext
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (!writeMode) ProfileHce.start(app, link)
                // Pause, not stop: Android delays onStop by seconds after the home button.
                Lifecycle.Event.ON_PAUSE -> ProfileHce.stop(app)
                else -> {}
            }
        }
        // Adding the observer replays ON_RESUME when the screen is already in front.
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            ProfileHce.stop(app)
        }
    }
    if (writeMode) {
        NfcWriteEffect(link) { writeResult = it }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (writeMode) "Write to an NFC tag" else "Share by NFC") },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.verticalScrollbar(scroll).verticalScroll(scroll).padding(end = 10.dp)) {
                if (!nfcOn) {
                    Text("NFC is off. Turn it on to share by NFC.", style = MaterialTheme.typography.bodyMedium, color = WarnAmber)
                    TextButton(onClick = {
                        context.startActivity(Intent(AndroidSettings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }) { Text("Open NFC settings") }
                }
                if (writeMode) {
                    Text(
                        "Hold a blank NFC tag (an NTAG sticker, for example) against the back of this phone. " +
                            "Anyone who taps the tag gets this profile to review in TAKwave. Anyone can read a tag, so keep it with the team.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    writeResult?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp)) }
                } else {
                    Text(
                        "Ready. Hold the back of this phone against the back of the other phone. The other phone opens this " +
                            "profile in TAKwave for review (unlock it first, or open its Team profile settings).",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "This phone answers NFC only while this window is open, and only with this profile.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                if (encryption != EncryptionMode.OFF) {
                    Text(
                        "Includes the encryption mode (${encryption.label}) but no keys: load them on each phone separately.",
                        style = MaterialTheme.typography.bodySmall,
                        color = WarnAmber,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    writeResult = null
                    writeMode = !writeMode
                }) { Text(if (writeMode) "Share phone to phone" else "Write to a tag") }
            }
        },
    )
}

/** Reader mode that writes [link] to the next tag held to the phone. */
@Composable
private fun NfcWriteEffect(link: String, onResult: (String) -> Unit) {
    val activity = LocalActivity.current ?: return
    val callback by rememberUpdatedState(onResult)
    DisposableEffect(link) {
        val main = ContextCompat.getMainExecutor(activity)
        NfcSupport.enableReader(activity) { tag ->
            val result = NfcProfileTags.writeLink(tag, link)
            main.execute { callback(result) }
        }
        onDispose { NfcSupport.disableReader(activity) }
    }
}
