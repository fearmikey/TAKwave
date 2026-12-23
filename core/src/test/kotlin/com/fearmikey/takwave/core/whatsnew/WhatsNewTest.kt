// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.whatsnew

import org.junit.Assert.assertEquals
import org.junit.Test

class WhatsNewTest {
    // Releases 1..7 have notes; 8 is a release candidate (no notes); 9 is the next release.
    private val upTo7 = (1..7).toSet()
    private val upTo9 = upTo7 + 9

    @Test
    fun freshInstallRecordsTheVersionAndShowsNothing() {
        assertEquals(WhatsNewAction.Record, WhatsNew.onLaunch(lastSeen = WhatsNew.NONE, current = 9, onboardingDone = false, available = upTo9))
    }

    @Test
    fun upgradeFromABuildWithoutThisFeatureShowsOnlyTheCurrentNotes() {
        assertEquals(WhatsNewAction.Show(listOf(9)), WhatsNew.onLaunch(WhatsNew.NONE, 9, onboardingDone = true, available = upTo9))
    }

    @Test
    fun upgradeFromABuildWithoutThisFeatureToAReleaseCandidateRecordsSilently() {
        assertEquals(WhatsNewAction.Record, WhatsNew.onLaunch(WhatsNew.NONE, 8, onboardingDone = true, available = upTo7))
    }

    @Test
    fun skippedReleasesAreShownNewestFirstAndCodesWithoutNotesAreLeftOut() {
        assertEquals(WhatsNewAction.Show(listOf(9, 7)), WhatsNew.onLaunch(6, 9, onboardingDone = true, available = upTo9))
        assertEquals(WhatsNewAction.Show(listOf(9)), WhatsNew.onLaunch(8, 9, onboardingDone = true, available = upTo9))
    }

    @Test
    fun theStoredVersionItselfIsNotShownAgain() {
        assertEquals(WhatsNewAction.Show(listOf(7)), WhatsNew.onLaunch(6, 7, onboardingDone = true, available = upTo7))
    }

    @Test
    fun anUpdateWithoutNotesRecordsSilently() {
        assertEquals(WhatsNewAction.Record, WhatsNew.onLaunch(7, 8, onboardingDone = true, available = upTo7))
    }

    @Test
    fun sameVersionDoesNothing() {
        assertEquals(WhatsNewAction.Idle, WhatsNew.onLaunch(9, 9, onboardingDone = true, available = upTo9))
        assertEquals(WhatsNewAction.Idle, WhatsNew.onLaunch(9, 9, onboardingDone = false, available = upTo9))
    }

    @Test
    fun aDowngradeRecordsTheOlderVersionSoTheNextUpgradeShowsItsNotes() {
        assertEquals(WhatsNewAction.Record, WhatsNew.onLaunch(9, 7, onboardingDone = true, available = upTo9))
    }

    @Test
    fun neverShownOverTheSetupGuideButStillDueAfterIt() {
        // "Run the setup guide again" after an update: wait, and show once the guide is finished.
        assertEquals(WhatsNewAction.Idle, WhatsNew.onLaunch(7, 9, onboardingDone = false, available = upTo9))
        assertEquals(WhatsNewAction.Show(listOf(9)), WhatsNew.onLaunch(7, 9, onboardingDone = true, available = upTo9))
    }

    @Test
    fun aboutShowsTheCurrentAndThePreviousNotes() {
        assertEquals(listOf(9, 7), WhatsNew.forAbout(current = 9, available = upTo9))
        // A release candidate has no notes of its own: the two latest releases before it.
        assertEquals(listOf(7, 6), WhatsNew.forAbout(current = 8, available = upTo7))
        assertEquals(listOf(1), WhatsNew.forAbout(current = 1, available = upTo9))
        assertEquals(emptyList<Int>(), WhatsNew.forAbout(current = 9, available = emptySet()))
    }

    @Test
    fun parsesTheGeneratedIndexSortedAndSkippingBadLines() {
        val index = "7 0.4.1\n1 0.1.0\n\n# comment\nx 1.0\n6\n6 0.4.0\r\n"
        assertEquals(
            listOf(ReleaseNote(1, "0.1.0"), ReleaseNote(6, "0.4.0"), ReleaseNote(7, "0.4.1")),
            WhatsNew.parseIndex(index),
        )
    }

    @Test
    fun aDuplicateCodeKeepsTheFirstName() {
        assertEquals(listOf(ReleaseNote(7, "0.4.1")), WhatsNew.parseIndex("7 0.4.1\n7 9.9.9\n"))
    }
}
