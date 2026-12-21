// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.whatsnew

/*
 * The "What's new" popup after an update (DECISIONS 186). The notes are the fastlane store
 * changelogs (fastlane/metadata/android/en-US/changelogs/<versionCode>.txt), copied into the
 * app's assets at build time with an index of "<versionCode> <versionName>" lines. Release
 * candidates get no changelog, so their codes simply have no notes.
 */

/** A release that has in-app notes: its versionCode and the versionName shown above them. */
data class ReleaseNote(val code: Int, val name: String)

/** What the app does about the popup at this moment. */
sealed interface WhatsNewAction {
    /** Nothing now: the version is already recorded, or the setup guide is open. */
    data object Idle : WhatsNewAction

    /** Store the current versionCode as seen, without showing anything. */
    data object Record : WhatsNewAction

    /** Show the notes of these versionCodes, newest first; store the current code when dismissed. */
    data class Show(val codes: List<Int>) : WhatsNewAction
}

object WhatsNew {
    /** Stored value meaning "never recorded" (versionCodes start at 1). */
    const val NONE = 0

    /**
     * Decides the popup for an app at versionCode [current] that last recorded [lastSeen]
     * ([NONE] if it never did), given the codes that have notes ([available]).
     *
     * Nothing recorded and the setup guide not finished: a fresh install, recorded silently.
     * Nothing recorded but the guide finished: an update from a build older than this feature,
     * shown as an update to [current] only (older notes would be a wall of text). Otherwise
     * every code after [lastSeen] up to [current] that has notes, never over the setup guide.
     * An update whose codes have no notes (a release candidate) or a downgrade is recorded
     * silently.
     */
    fun onLaunch(lastSeen: Int, current: Int, onboardingDone: Boolean, available: Collection<Int>): WhatsNewAction {
        if (lastSeen == NONE && !onboardingDone) return WhatsNewAction.Record
        if (lastSeen == current) return WhatsNewAction.Idle
        if (lastSeen > current) return WhatsNewAction.Record
        if (!onboardingDone) return WhatsNewAction.Idle
        val after = if (lastSeen == NONE) current - 1 else lastSeen
        val codes = available.filter { it in (after + 1)..current }.distinct().sortedDescending()
        return if (codes.isEmpty()) WhatsNewAction.Record else WhatsNewAction.Show(codes)
    }

    /** The About screen's notes: the latest [count] codes up to [current] that have notes, newest first. */
    fun forAbout(current: Int, available: Collection<Int>, count: Int = 2): List<Int> =
        available.filter { it in 1..current }.distinct().sortedDescending().take(count)

    /**
     * Reads the generated index: one "<versionCode> <versionName>" per line. Blank, comment and
     * malformed lines are skipped; a repeated code keeps its first name. Sorted by code.
     */
    fun parseIndex(text: String): List<ReleaseNote> {
        val notes = LinkedHashMap<Int, ReleaseNote>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val code = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: continue
            notes.putIfAbsent(code, ReleaseNote(code, parts[1]))
        }
        return notes.values.sortedBy { it.code }
    }
}
