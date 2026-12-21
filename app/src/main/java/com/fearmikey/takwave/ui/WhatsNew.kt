// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fearmikey.takwave.AppContainer
import com.fearmikey.takwave.core.whatsnew.ReleaseNote
import com.fearmikey.takwave.core.whatsnew.WhatsNew
import com.fearmikey.takwave.core.whatsnew.WhatsNewAction
import com.fearmikey.takwave.data.Settings

/** The installed app's versionCode and versionName. */
data class AppVersion(val code: Int, val name: String)

fun installedVersion(context: Context): AppVersion = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    AppVersion(info.longVersionCode.toInt(), info.versionName ?: "?")
} catch (e: Exception) {
    AppVersion(0, "?")
}

/**
 * The release notes built into the APK: the fastlane store changelogs, copied to
 * assets/whatsnew/<versionCode>.txt with an index of names by the build (DECISIONS 186).
 */
class WhatsNewNotes private constructor(private val context: Context, val releases: List<ReleaseNote>) {
    val codes: Set<Int> = releases.mapTo(LinkedHashSet()) { it.code }

    /** One block per code that has notes, in the order given. */
    fun blocks(codes: List<Int>): List<Pair<ReleaseNote, String>> = codes.mapNotNull { code ->
        val release = releases.firstOrNull { it.code == code } ?: return@mapNotNull null
        val text = read("$DIR/$code.txt")?.trim() ?: return@mapNotNull null
        release to text
    }

    private fun read(path: String): String? = try {
        context.assets.open(path).use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val DIR = "whatsnew"

        fun load(context: Context): WhatsNewNotes {
            val app = context.applicationContext
            val index = WhatsNewNotes(app, emptyList()).read("$DIR/index.txt").orEmpty()
            return WhatsNewNotes(app, WhatsNew.parseIndex(index))
        }
    }
}

/**
 * Shows "What's new" the first time the app opens after an update; see [WhatsNew.onLaunch].
 * The version is recorded when the dialog is closed, so a crash or kill before that shows it
 * again. [canShow] is false while another dialog needs the screen; the setup guide is handled
 * by [WhatsNew.onLaunch] itself, so this is called on every screen, the guide included.
 */
@Composable
fun WhatsNewOnUpdate(container: AppContainer, settings: Settings, canShow: Boolean) {
    val context = LocalContext.current
    val version = remember { installedVersion(context) }
    val notes = remember { WhatsNewNotes.load(context) }
    // Closed in this session: hides the dialog until the saved value arrives.
    var closed by rememberSaveable { mutableIntStateOf(0) }
    if (version.code <= 0) return
    val action = WhatsNew.onLaunch(settings.lastSeenVersionCode, version.code, settings.onboardingDone, notes.codes)
    fun record() = container.settingsStore.launchUpdate { it.copy(lastSeenVersionCode = version.code) }
    when (action) {
        WhatsNewAction.Idle -> Unit
        WhatsNewAction.Record -> LaunchedEffect(version.code) { record() }
        is WhatsNewAction.Show -> if (canShow && closed != version.code) {
            val blocks = remember(action.codes) { notes.blocks(action.codes) }
            WhatsNewDialog(version, blocks) {
                closed = version.code
                record()
            }
        }
    }
}

/**
 * The notes of [blocks] under a "Version x.y.z" heading each, scrollable, with one OK button.
 * The title names the [installed] version only when its own notes are shown (a release
 * candidate has none, so About shows the releases before it under a plain title).
 */
@Composable
fun WhatsNewDialog(installed: AppVersion, blocks: List<Pair<ReleaseNote, String>>, onDismiss: () -> Unit) {
    val ownNotes = blocks.firstOrNull()?.first?.code == installed.code
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        title = { Text(if (ownNotes) "What's new in TAKwave ${installed.name}" else "What's new in TAKwave") },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.verticalScrollbar(scroll).verticalScroll(scroll).padding(end = 10.dp)) {
                if (blocks.isEmpty()) {
                    Text("No release notes in this build.", style = MaterialTheme.typography.bodyMedium)
                }
                blocks.forEachIndexed { i, (release, text) ->
                    Text(
                        "Version ${release.name}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = if (i == 0) 0.dp else 16.dp, bottom = 4.dp),
                    )
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
    )
}
