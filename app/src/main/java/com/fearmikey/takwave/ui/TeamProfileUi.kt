// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.fearmikey.takwave.AppContainer
import com.fearmikey.takwave.R
import com.fearmikey.takwave.core.profile.TeamProfile
import com.fearmikey.takwave.data.EncryptionMode
import com.fearmikey.takwave.data.Settings
import com.fearmikey.takwave.data.restartChangesFrom
import com.fearmikey.takwave.data.profileChanges
import com.fearmikey.takwave.data.toTeamProfile
import com.fearmikey.takwave.data.withTeamProfile
import com.fearmikey.takwave.core.qr.CameraAsk
import com.fearmikey.takwave.core.qr.ScanResult
import com.fearmikey.takwave.net.Sharing
import com.fearmikey.takwave.nfc.NfcSupport
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/** Settings section: share this station's team settings, or load a profile from a teammate. */
@Composable
internal fun TeamProfileSection(container: AppContainer, settings: Settings) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sharing by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val hasCamera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var cameraRationale by rememberSaveable { mutableStateOf(false) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    val appName = stringResource(R.string.app_name)
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraDenied = !granted
        scanning = granted
        if (!granted) cameraRefusedBefore(context, true)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) { readSmallText(context, uri) }
                if (text == null) message = "Could not read that file." else container.pendingProfile.value = text
            }
        }
    }

    Section("Team profile", info = HelpText.TEAM_PROFILE + "\n\n" + HelpText.TEAM_PROFILE_SCAN + "\n\n" + HelpText.TEAM_PROFILE_NFC) {
        Text(
            "Share the settings your team has to agree on, or load a teammate's. Keys and passphrases are never included.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { sharing = true }) { Text("Share my setup") }
        if (hasCamera) {
            OutlinedButton(onClick = {
                message = null
                val next = CameraAsk.next(
                    granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
                    refusedBefore = cameraRefusedBefore(context),
                    androidWouldExplain = context.findActivity()
                        ?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA) } == true,
                )
                when (next) {
                    CameraAsk.Next.SCAN -> {
                        cameraDenied = false
                        scanning = true
                    }
                    CameraAsk.Next.EXPLAIN -> cameraRationale = true
                    // Denied for good: Android answers at once, and the note below says where to turn it on.
                    CameraAsk.Next.ASK_ANDROID -> cameraPermission.launch(Manifest.permission.CAMERA)
                }
            }) { Text("Scan QR code") }
        }
        Row {
            OutlinedButton(onClick = {
                message = null
                picker.launch(arrayOf("text/plain", "*/*"))
            }) { Text("Load from file") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                val text = clipboardText(context)
                if (text.isNullOrBlank()) {
                    message = "The clipboard is empty. Copy the profile link first."
                } else {
                    message = null
                    container.pendingProfile.value = text.take(TeamProfile.MAX_LENGTH + 1)
                }
            }) { Text("Paste") }
        }
        if (remember { NfcSupport.canRead(context) }) {
            Text(
                "Or, with NFC on, hold a phone that shares its setup by NFC (or a TAKwave NFC tag) against this one while this page is open.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = WarnAmber) }
        if (cameraDenied) {
            Text(
                "Camera access is off, so $appName cannot scan. Allow Camera for $appName in Android settings " +
                    "(Apps > $appName > Permissions), or use Paste or Load from file.",
                style = MaterialTheme.typography.bodyMedium,
                color = WarnAmber,
            )
            TextButton(onClick = {
                context.startActivity(
                    Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }) { Text("Open app settings") }
        }
    }
    if (sharing) ProfileShareDialog(settings) { sharing = false }
    // Reading a phone that shares by NFC, or a tag. Off while sharing: reader mode stops this phone acting as a tag.
    NfcReaderEffect(active = !sharing && !scanning) { link ->
        when (val r = ScanResult.of(link ?: "")) {
            // The same review and confirmation as a pasted link; nothing is applied from here.
            is ScanResult.Profile -> {
                message = null
                container.pendingProfile.value = r.link.take(TeamProfile.MAX_LENGTH + 1)
            }
            is ScanResult.NotTakwave -> message = "That NFC tag or phone did not have a TAKwave team profile."
        }
    }
    if (cameraRationale) {
        AlertDialog(
            onDismissRequest = { cameraRationale = false },
            title = { Text("Use the camera?") },
            text = {
                Text(
                    "$appName uses the camera only while the scanner is open, to read a team profile QR code. " +
                        "Frames are read on this phone and never saved or sent. Android asks you next.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    cameraRationale = false
                    cameraPermission.launch(Manifest.permission.CAMERA)
                }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { cameraRationale = false }) { Text("Not now") } },
        )
    }
    if (scanning) {
        QrScannerDialog(
            onProfile = { link ->
                scanning = false
                // The same review and confirmation as a pasted link; nothing is applied from here.
                container.pendingProfile.value = link.take(TeamProfile.MAX_LENGTH + 1)
            },
            onDismiss = { scanning = false },
        )
    }
}

/** Shows this station's profile as a QR code, with options to share it as a file or copy it as text. */
@Composable
private fun ProfileShareDialog(settings: Settings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    var assignText by rememberSaveable { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    var nfc by rememberSaveable { mutableStateOf(false) }
    val canShareNfc = remember { NfcSupport.canShare(context) }
    val assignments = remember(assignText, settings.slotCount) {
        runCatching { TeamProfile.parseAssignments(assignText, settings.slotCount) }
    }
    val profile = remember(name, assignments, settings) {
        assignments.getOrNull()?.let { settings.toTeamProfile(name, it) }
    }
    val link = profile?.toUri()
    val fileName = profile?.fileName() ?: "takwave-profile.txt"
    // Save to: Android's own file picker, so the file keeps its name wherever it is saved.
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val l = link
        if (uri != null && l != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write((l + "\n").toByteArray()) }
                            ?: error("the folder could not be opened")
                    }.fold({ "Saved the team profile." }, { "Could not save: ${it.message}" })
                }
                Toast.makeText(context, result, Toast.LENGTH_LONG).show()
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Share my setup") },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.verticalScrollbar(scroll).verticalScroll(scroll).padding(end = 10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(TeamProfile.MAX_NAME) },
                    label = { Text("Profile name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (settings.slotted) {
                    OutlinedTextField(
                        value = assignText,
                        onValueChange = { assignText = it.take(1024) },
                        label = { Text("Slot assignments (optional)") },
                        isError = assignments.isFailure,
                        supportingText = {
                            Text(assignments.exceptionOrNull()?.message ?: "One per line, for example N0CALL=1 or N0CALL-7=2")
                        },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
                if (link != null) {
                    Spacer(Modifier.height(8.dp))
                    QrCode(link, Modifier.fillMaxWidth().aspectRatio(1f))
                    Text(
                        "Scan it with Scan QR code in TAKwave (or the camera app) on the other phone, or send it as a file or text.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Row {
                        OutlinedButton(onClick = { saver.launch(fileName) }, modifier = Modifier.padding(top = 6.dp)) { Text("Save to…") }
                        if (canShareNfc) {
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick = { nfc = true }, modifier = Modifier.padding(top = 6.dp)) { Text("Share by NFC") }
                        }
                    }
                }
                if (settings.encryption != EncryptionMode.OFF) {
                    Text(
                        "Includes the encryption mode (${settings.encryption.label}) but no keys: load them on each phone separately.",
                        style = MaterialTheme.typography.bodySmall,
                        color = WarnAmber,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (copied) Text("Copied.", style = MaterialTheme.typography.bodySmall, color = RxGreen)
            }
        },
        confirmButton = {
            TextButton(enabled = link != null, onClick = {
                val l = link ?: return@TextButton
                scope.launch(Dispatchers.IO) { Sharing.shareProfile(context.applicationContext, l, fileName) }
            }) { Text("Share file") }
        },
        dismissButton = {
            Row {
                TextButton(enabled = link != null, onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("TAKwave team profile", link))
                    copied = true
                }) { Text("Copy") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
    val nfcLink = link
    if (nfc && nfcLink != null) NfcShareDialog(nfcLink, settings.encryption) { nfc = false }
}

/**
 * Asks before applying a profile that arrived from a link, a file or the clipboard, and shows
 * exactly what it would change. Nothing is applied without the operator's confirmation.
 */
@Composable
internal fun ProfileImportDialog(container: AppContainer, settings: Settings, text: String, onDismiss: () -> Unit) {
    val parsed = remember(text, settings) {
        runCatching {
            val profile = TeamProfile.parse(text)
            profile to settings.withTeamProfile(profile)
        }
    }
    val result = parsed.getOrNull()
    val changes = remember(result) { result?.let { profileChanges(settings, it.second) } ?: emptyList() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Load team profile?") },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.verticalScrollbar(scroll).verticalScroll(scroll).padding(end = 10.dp)) {
                if (result == null) {
                    Text(
                        "This is not a usable TAKwave profile: ${parsed.exceptionOrNull()?.message}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    return@Column
                }
                val (profile, updated) = result
                if (profile.name.isNotEmpty()) {
                    Text("“${profile.name}”", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                }
                if (changes.isEmpty()) {
                    Text("Your settings already match this profile.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text("These settings will change:", style = MaterialTheme.typography.bodyMedium)
                    for (c in changes) Text("• $c", style = MaterialTheme.typography.bodySmall)
                }
                if (profile.slotAssignments.isNotEmpty()) {
                    val own = settings.address
                    val note = when {
                        own == null -> "Set your callsign first to pick up your slot number from this profile."
                        profile.slotFor(own.toString()) == null -> "$own is not in this profile's slot list; your slot number stays as it is."
                        else -> null
                    }
                    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = WarnAmber, modifier = Modifier.padding(top = 6.dp)) }
                }
                if (updated.encryption != EncryptionMode.OFF && updated.encryption != settings.encryption) {
                    WarningCard(
                        "This profile turns on encryption (${updated.encryption.label}). Encryption is NOT permitted on " +
                            "amateur radio frequencies. The profile carries no keys: until you load them, TAKwave will not transmit.",
                    )
                }
                if (updated.callsignHidden && !settings.callsignHidden) {
                    WarningCard(
                        "This profile also encrypts your callsign, so your packets no longer identify your station. " +
                            "Identify it some other way as your license requires.",
                    )
                }
                if (changes.isNotEmpty()) {
                    Text(
                        if (updated.restartChangesFrom(settings).isEmpty()) "Changes take effect right away."
                        else "Some changes take effect the next time the gateway starts; the rest right away.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (result != null && changes.isNotEmpty()) {
                TextButton(onClick = {
                    val profile = result.first
                    // Saved in the store's own scope: this dialog's scope ends with onDismiss, which used
                    // to cancel the save before it ran. Applied to the settings as they are then, in case
                    // they changed while the dialog was open.
                    container.settingsStore.launchUpdate { current -> runCatching { current.withTeamProfile(profile) }.getOrDefault(current) }
                    onDismiss()
                }) { Text("Apply") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (result != null && changes.isNotEmpty()) "Cancel" else "Close") } },
    )
}

/** Draws [text] as a QR code (error correction level M), or a note when it does not fit. */
@Composable
private fun QrCode(text: String, modifier: Modifier) {
    val matrix = remember(text) {
        runCatching {
            QRCodeWriter().encode(
                text, BarcodeFormat.QR_CODE, 0, 0,
                mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
            )
        }.getOrNull()
    }
    if (matrix == null) {
        Text("Too long for a QR code; share it as a file instead.", style = MaterialTheme.typography.bodySmall, color = WarnAmber)
        return
    }
    Canvas(modifier.background(Color.White).semantics { contentDescription = "QR code of the team profile" }) {
        val cell = size.minDimension / matrix.width
        // Round up so neighboring modules overlap slightly instead of leaving hairline gaps.
        val module = Size(ceil(cell), ceil(cell))
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) drawRect(Color.Black, topLeft = Offset(x * cell, y * cell), size = module)
            }
        }
    }
}

private fun clipboardText(context: Context): String? {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

/** Reads at most one byte more than a profile may hold, so an oversized file is refused by the parser, not loaded into memory. */
private fun readSmallText(context: Context, uri: Uri): String? = try {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val buf = ByteArray(TeamProfile.MAX_LENGTH + 1)
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        String(buf, 0, n, Charsets.UTF_8)
    }
} catch (_: Exception) {
    null
}

/** Whether Android refused the camera to an earlier Scan QR code on this install (see [CameraAsk]). */
private fun cameraRefusedBefore(context: Context): Boolean =
    context.getSharedPreferences(PERMISSION_PREFS, Context.MODE_PRIVATE).getBoolean(CAMERA_REFUSED, false)

private fun cameraRefusedBefore(context: Context, refused: Boolean) =
    context.getSharedPreferences(PERMISSION_PREFS, Context.MODE_PRIVATE).edit { putBoolean(CAMERA_REFUSED, refused) }

private const val PERMISSION_PREFS = "permissions"
private const val CAMERA_REFUSED = "camera_refused"

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
