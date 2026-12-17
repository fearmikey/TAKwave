// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.sched

import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.codec.TakMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Settings changed while the gateway runs take effect on the next decision (DECISIONS 176). */
class LiveReconfigureTest {
    private val clock = FakeClock()
    private val everyone: (TakMessage) -> String? = { null }
    private val settle = RepeatStore.RELAY_DELAY_MS + RepeatStore.RELAY_JITTER_MS

    private fun pli() = PliMessage("u", "NOVA", "a-f-G-U-C", 415_000_000, -713_000_000)
    private fun chat(id: String) = ChatMessage(id, "uid", "NOVA", "All Chat Rooms", "All Chat Rooms", "hi")

    @Test
    fun aShorterPliIntervalAppliesToTheNextReport() {
        val s = PliScheduler(PliConfig(baseIntervalS = 60))
        s.update(pli(), clock.now)
        assertEquals(1, s.due(clock.now).size)
        clock.advance(20_000)
        s.update(pli(), clock.now)
        assertTrue("not due yet under the 60 s interval", s.due(clock.now).isEmpty())
        s.config = PliConfig(baseIntervalS = 20, minIntervalS = 5)
        assertEquals(1, s.due(clock.now).size)
    }

    @Test
    fun aLongerPliIntervalHoldsTheNextReportBack() {
        val s = PliScheduler(PliConfig(baseIntervalS = 30))
        s.update(pli(), clock.now)
        s.due(clock.now)
        s.config = PliConfig(baseIntervalS = 120)
        clock.advance(60_000)
        s.update(pli(), clock.now)
        assertTrue(s.due(clock.now).isEmpty())
        clock.advance(60_000)
        s.update(pli(), clock.now)
        assertEquals(1, s.due(clock.now).size)
    }

    @Test
    fun switchingRelayOffDropsHeldRelaysAndKeepsOwnMessages() {
        val s = RepeatStore(RepeatConfig(relay = true), Random(1))
        s.onRf(chat("theirs"), "A", isNew = true, mayRelay = true, present = setOf("A"), nowMs = clock.now)
        s.onOwnSent(chat("mine"), emptySet(), clock.now)
        assertEquals(2, s.size)
        val dropped = s.reconfigure(RepeatConfig(relay = false), clock.now)
        assertEquals(1, dropped)
        assertEquals(1, s.size)
        clock.advance(settle)
        assertNull("a relay after relaying was switched off", s.nextDue(clock.now, setOf("A")))
        // New traffic heard from others is no longer taken either.
        s.onRf(chat("later"), "A", isNew = true, mayRelay = true, present = setOf("A"), nowMs = clock.now)
        assertEquals(1, s.size)
    }

    @Test
    fun switchingResendOffDropsOwnHeldMessages() {
        val s = RepeatStore(RepeatConfig(), Random(1))
        s.onOwnSent(chat("mine"), emptySet(), clock.now)
        assertEquals(1, s.reconfigure(RepeatConfig(resendOwn = false), clock.now))
        assertEquals(0, s.size)
        s.onOwnSent(chat("next"), emptySet(), clock.now)
        assertEquals(0, s.size)
    }

    @Test
    fun tighterLimitsApplyToWhatIsAlreadyHeld() {
        val s = RepeatStore(RepeatConfig(maxRepeats = 3, minGapMs = 60_000, budgetPer10Min = 100), Random(1))
        s.onOwnSent(chat("1"), emptySet(), clock.now)
        clock.advance(61_000)
        s.onStationHeard("B", clock.now, everyone)
        clock.advance(settle)
        assertNotNull(s.nextDue(clock.now, setOf("B")))
        // One repeat made; a limit of one means it is done.
        assertEquals(1, s.reconfigure(RepeatConfig(maxRepeats = 1, minGapMs = 60_000, budgetPer10Min = 100), clock.now))
        assertEquals(0, s.size)

        s.onOwnSent(chat("2"), emptySet(), clock.now)
        clock.advance(11 * 60_000L)
        // Held for 11 minutes: a 10 minute hold time ends it now.
        assertEquals(1, s.reconfigure(RepeatConfig(holdMs = 10 * 60_000L), clock.now))
        assertEquals(0, s.size)
    }

    @Test
    fun aLowerBudgetAppliesToTheNextRepeat() {
        val s = RepeatStore(RepeatConfig(budgetPer10Min = 6), Random(1))
        for (i in 1..4) s.onOwnSent(chat("$i"), emptySet(), clock.now)
        clock.advance(5 * 60_000)
        s.onStationHeard("B", clock.now, everyone)
        clock.advance(settle)
        assertNotNull(s.nextDue(clock.now, setOf("B")))
        s.reconfigure(RepeatConfig(budgetPer10Min = 1), clock.now)
        assertNull(s.nextDue(clock.now, setOf("B")))
        // Nothing is dropped: the rest wait for the budget window to move on.
        assertEquals(4, s.size)
    }
}
