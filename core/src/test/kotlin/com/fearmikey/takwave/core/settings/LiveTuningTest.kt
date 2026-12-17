// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.settings

import com.fearmikey.takwave.core.sched.SlotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTuningTest {
    @Test
    fun mapsToTheConfigsTheGatewayAndModemUse() {
        val t = LiveTuning(
            pliBaseS = 30, pliMinS = 5, pliDistanceM = 20, pliHeadingDeg = 45,
            resendOwn = false, relay = true, repeatHoldMin = 10, repeatMax = 2, repeatGapS = 60, repeatBudget = 4,
            txDelayMs = 400, txTailMs = 50, txLevel = 80, txTimeoutS = 7,
            slotTimeMs = 50, persistence = 127, energyThreshold = 12, fx25CheckBytes = 32,
        )
        val pli = t.pliConfig()
        assertEquals(30, pli.baseIntervalS)
        assertEquals(5, pli.minIntervalS)
        assertEquals(20.0, pli.distanceM, 0.0)
        assertEquals(45, pli.headingDeg)

        val repeat = t.repeatConfig()
        assertFalse(repeat.resendOwn)
        assertTrue(repeat.relay)
        assertEquals(10 * 60_000L, repeat.holdMs)
        assertEquals(2, repeat.maxRepeats)
        assertEquals(60_000L, repeat.minGapMs)
        assertEquals(4, repeat.budgetPer10Min)

        val slots = SlotConfig(slotMs = 2000, slotCount = 4, slotIndex = 1)
        val modem = t.modemConfig(slots)
        assertEquals(400, modem.txDelayMs)
        assertEquals(50, modem.txTailMs)
        assertEquals(0.8, modem.amplitude, 1e-9)
        assertEquals(7_000, modem.txTimeoutMs)
        assertEquals(50, modem.slotTimeMs)
        assertEquals(127, modem.persistence)
        assertEquals(0.12f, modem.energyThreshold, 1e-6f)
        assertEquals(32, modem.fx25CheckBytes)
        assertEquals(slots, modem.slots)
    }

    @Test
    fun defaultsMatchTheConfigDefaults() {
        val t = LiveTuning()
        assertEquals(com.fearmikey.takwave.core.sched.PliConfig(), t.pliConfig())
        assertEquals(com.fearmikey.takwave.core.sched.RepeatConfig(), t.repeatConfig())
        assertEquals(com.fearmikey.takwave.core.io.ModemConfig(), t.modemConfig(null))
    }

    @Test
    fun changesListOnlyWhatChangedWithOldAndNewValue() {
        val before = LiveTuning()
        assertEquals(emptyList<String>(), before.changesFrom(before))
        val after = before.copy(pliBaseS = 20, txLevel = 80, relay = true)
        assertEquals(
            listOf("PLI interval 60 s → 20 s", "Relay off → on", "TX audio level 50% → 80%"),
            after.changesFrom(before),
        )
    }

    @Test
    fun everyValueHasAChangeLine() {
        // A value added to LiveTuning without a line in changesFrom would be applied silently.
        val base = LiveTuning()
        val changed = listOf(
            base.copy(pliBaseS = 1), base.copy(pliMinS = 1), base.copy(pliDistanceM = 1), base.copy(pliHeadingDeg = 1),
            base.copy(resendOwn = false), base.copy(relay = true), base.copy(repeatHoldMin = 1), base.copy(repeatMax = 1),
            base.copy(repeatGapS = 1), base.copy(repeatBudget = 1), base.copy(txDelayMs = 1), base.copy(txTailMs = 1),
            base.copy(txLevel = 1), base.copy(txTimeoutS = 1), base.copy(slotTimeMs = 1), base.copy(persistence = 1),
            base.copy(energyThreshold = 1), base.copy(fx25CheckBytes = 16), base.copy(slotted = true),
            base.copy(slotLengthMs = 1000), base.copy(slotCount = 2), base.copy(slotIndex = 1), base.copy(gnssTime = true),
            base.copy(alertReceipts = false), base.copy(chatReceipts = true),
        )
        assertEquals(LiveTuning::class.java.declaredFields.count { !java.lang.reflect.Modifier.isStatic(it.modifiers) }, changed.size)
        for (c in changed) assertEquals(c.toString(), 1, c.changesFrom(base).size)
    }

    @Test
    fun slotChangesAreToldApart() {
        val base = LiveTuning()
        assertFalse(base.copy(txLevel = 90, slotTimeMs = 20).slotsChangedFrom(base))
        assertTrue(base.copy(slotted = true).slotsChangedFrom(base))
        assertTrue(base.copy(slotCount = 4).slotsChangedFrom(base))
        assertTrue(base.copy(gnssTime = true).slotsChangedFrom(base))
    }

    private data class Fake(val call: String = "N0CALL", val port: Int = 8099, val level: Int = 50, val other: Int = 0)

    private val groups = listOf<RestartGroup<Fake>>(
        RestartGroup("Callsign") { it.call },
        RestartGroup("TAK server port") { it.port },
    )

    @Test
    fun restartChangesNameTheGroupsThatDiffer() {
        val running = Fake()
        assertEquals(emptyList<String>(), RestartCheck.changes(groups, running, running.copy(level = 90), restartFieldsEqual = true))
        assertEquals(
            listOf("Callsign", "TAK server port"),
            RestartCheck.changes(groups, running, running.copy(call = "W1AW", port = 8100), restartFieldsEqual = false),
        )
    }

    @Test
    fun anUnnamedRestartChangeStillAsksForARestart() {
        val running = Fake()
        assertEquals(
            listOf(RestartCheck.OTHER),
            RestartCheck.changes(groups, running, running.copy(other = 1), restartFieldsEqual = false),
        )
    }
}
