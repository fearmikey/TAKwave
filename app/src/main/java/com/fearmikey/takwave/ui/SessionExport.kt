// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fearmikey.takwave.AppContainer
import com.fearmikey.takwave.core.export.AfterActionFormat
import com.fearmikey.takwave.core.export.LogRecord
import com.fearmikey.takwave.core.export.SessionRecorder
import com.fearmikey.takwave.net.Sharing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What the after-action export can write. Everything is built on the phone from data it already holds. */
internal enum class ExportFormat(val label: String, val detail: String, val extension: String, val mime: String, val stem: String) {
    GPX("Tracks (GPX)", "Each station's positions with times, for map and GIS apps.", "gpx", "application/gpx+xml", "takwave-session"),
    KML("Tracks (KML)", "Stations, tracks, markers and alerts, for ATAK and Google Earth.", "kml", "application/vnd.google-earth.kml+xml", "takwave-session"),
    CSV("Packet log (CSV)", "Every logged packet with time, station and relay marks, for a spreadsheet.", "csv", "text/csv", "takwave-log"),
    TEXT("Packet log (text)", "The log as shown on the Log screen.", "txt", "text/plain", "takwave-log"),
}

/** Builds the file text for [format] from the current session and packet log. */
internal fun buildExport(container: AppContainer, format: ExportFormat, nowMs: Long = System.currentTimeMillis()): String = when (format) {
    ExportFormat.GPX -> AfterActionFormat.gpx(container.session.snapshot(nowMs))
    ExportFormat.KML -> AfterActionFormat.kml(container.session.snapshot(nowMs))
    ExportFormat.CSV -> AfterActionFormat.packetLogCsv(
        container.log.entries.value.map { LogRecord(it.timeMs, it.kind.name, it.summary, it.size, it.hex) },
    )
    ExportFormat.TEXT -> container.log.asText()
}

internal fun exportFileName(format: ExportFormat, nowMs: Long = System.currentTimeMillis()): String =
    "${format.stem}-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date(nowMs))}.${format.extension}"

/** Opens the after-action export dialog; used under the Heard list on Status and on the Log screen. */
@Composable
internal fun SessionExportButton(container: AppContainer, modifier: Modifier = Modifier, label: String = "Export session") {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = modifier) { Text(label) }
    if (open) SessionExportDialog(container) { open = false }
}

@Composable
private fun SessionExportDialog(container: AppContainer, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    val snapshot = remember { container.session.snapshot(System.currentTimeMillis()) }
    val positions = snapshot.stations.sumOf { it.points.size }

    // One "Save to" launcher per format: CreateDocument takes its MIME type up front.
    val savers = ExportFormat.entries.associateWith { format ->
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(format.mime)) { uri ->
            if (uri != null) {
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { writeTo(context, uri, buildExport(container, format)) }
                            .fold({ "Saved ${format.label}." }, { "Could not save: ${it.message}" })
                    }
                    // A toast: the dialog's own state is not reliably shown again after the picker returns.
                    Toast.makeText(context, result, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export session") },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.verticalScrollbar(scroll).verticalScroll(scroll).padding(end = 10.dp)) {
                val since = if (snapshot.startedMs == null) {
                    "The gateway has not run since TAKwave started, so there are no tracks yet."
                } else {
                    "Since the gateway last started: ${snapshot.stations.size} station(s) heard, $positions position(s)."
                }
                Text(since, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Files are made on this phone. Share sends them to an app you pick; Save to… puts them in a folder you pick. " +
                        "Encryption keys and settings are never included. " +
                        "Up to ${SessionRecorder.DEFAULT_MAX_POINTS} positions are kept per station.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
                for (format in ExportFormat.entries) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(format.label, style = MaterialTheme.typography.titleSmall)
                            Text(format.detail, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        TextButton(onClick = {
                            message = null
                            val app = context.applicationContext
                            scope.launch(Dispatchers.IO) {
                                try {
                                    Sharing.shareText(
                                        app, exportFileName(format), format.mime, "Export ${format.label}", buildExport(container, format),
                                        replaces = Regex("${format.stem}-\\d{8}-\\d{4}\\.${format.extension}"),
                                    )
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) { message = "Could not export: ${e.message}" }
                                }
                            }
                        }) { Text("Share") }
                        TextButton(onClick = {
                            message = null
                            savers.getValue(format).launch(exportFileName(format))
                        }) { Text("Save to…") }
                    }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private fun writeTo(context: Context, uri: Uri, text: String) {
    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("no output stream")
    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
}
