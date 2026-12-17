// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.sched

import com.fearmikey.takwave.core.codec.EmergencyKind
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.ReceiptKind
import com.fearmikey.takwave.core.codec.ReceiptMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class ReceiptSchedulerTest {
    private var now = 1_000_000L

    private fun alert(sender: String = "ANDROID-00000000000000a1", kind: EmergencyKind = EmergencyKind.ALERT_911) =
        EmergencyMessage("$sender-9-1-1", sender, kind, "A-Alert", "A", 1, 2)

    private fun drain(s: ReceiptScheduler, ms: Long, step: Long = 500): List<ReceiptMessage> {
        val out = ArrayList<ReceiptMessage>()
        val end = now + ms
        while (now < end) {
            now += step
            out += s.due(now, "BRAVO", 10, 20)
        }
        return out
    }

    @Test
    fun oneAlertReceiptAfterARandomDelay() {
        val s = ReceiptScheduler(ReceiptConfig(), Random(3))
        assertTrue(s.onAlertHeard(alert(), now))
        // Never sent at once: the stations that heard the alert key up at different times.
        assertTrue(s.due(now, "BRAVO", 10, 20).isEmpty())
        assertTrue(s.due(now + 999, "BRAVO", 10, 20).isEmpty())
        val sent = drain(s, 7_000)
        assertEquals(1, sent.size)
        val r = sent.single()
        assertEquals(ReceiptKind.ALERT_HEARD, r.kind)
        assertEquals(listOf(ReceiptMessage.shortId(alert().uid)), r.ids)
        assertEquals("BRAVO", r.callsign)
        assertEquals(10, r.latE7)
        // The author's 30-second repeats get no further receipts.
        for (i in 1..10) {
            now += 30_000
            assertFalse(s.onAlertHeard(alert(), now))
        }
        assertTrue(drain(s, 10_000).isEmpty())
    }

    @Test
    fun delayStaysWithinItsBounds() {
        for (seed in 0L..40L) {
            val s = ReceiptScheduler(ReceiptConfig(), Random(seed))
            val heard = now
            s.onAlertHeard(alert(), heard)
            var at = heard
            while (s.due(at, null, null, null).isEmpty()) at += 100
            assertTrue("seed $seed: ${at - heard}", at - heard in 1_000L..6_100L)
            now += 100_000
        }
    }

    @Test
    fun newReceiptOnlyAfterCancelAndRaiseOrALongSilence() {
        val s = ReceiptScheduler(ReceiptConfig(), Random(1))
        s.onAlertHeard(alert(), now)
        assertEquals(1, drain(s, 7_000).size)
        // A different kind of alert under the same uid is the same raising.
        assertFalse(s.onAlertHeard(alert(kind = EmergencyKind.IN_CONTACT), now))
        // Canceled and raised again: a new receipt.
        assertFalse(s.onAlertHeard(alert(kind = EmergencyKind.CANCEL), now))
        assertTrue(s.onAlertHeard(alert(), now))
        assertEquals(1, drain(s, 7_000).size)
        // Out of range for longer than the forget time, then heard again: the author learns we are back.
        now += 10 * 60_000L + 1
        assertTrue(s.onAlertHeard(alert(), now))
        assertEquals(1, drain(s, 7_000).size)
    }

    @Test
    fun cancelBeforeTheReceiptLeavesCallsItOff() {
        val s = ReceiptScheduler(ReceiptConfig(), Random(1))
        s.onAlertHeard(alert(), now)
        s.onAlertHeard(alert(kind = EmergencyKind.CANCEL), now + 200)
        assertEquals(0, s.pending)
        assertTrue(drain(s, 10_000).isEmpty())
    }

    @Test
    fun alertsHeardTogetherShareOneReceipt() {
        val s = ReceiptScheduler(ReceiptConfig(), Random(1))
        s.onAlertHeard(alert("ANDROID-00000000000000a1"), now)
        s.onAlertHeard(alert("ANDROID-00000000000000a2"), now + 300)
        val sent = drain(s, 7_000)
        assertEquals(1, sent.size)
        assertEquals(2, sent.single().ids.size)
    }

    @Test
    fun positionAndCallsignOnlyWhenKnown() {
        val s = ReceiptScheduler(ReceiptConfig(), Random(1))
        s.onAlertHeard(alert(), now)
        val r = s.due(now + 10_000, null, 5, null).single()
        assertNull(r.callsign)
        assertNull(r.latE7)
        assertFalse(r.hasPosition)
    }

    @Test
    fun alertReceiptsCanBeSwitchedOff() {
        val s = ReceiptScheduler(ReceiptConfig(alerts = false), Random(1))
        assertFalse(s.onAlertHeard(alert(), now))
        assertTrue(drain(s, 10_000).isEmpty())
    }

    @Test
    fun chatReceiptsAreOffByDefault() {
        val s = ReceiptScheduler(ReceiptConfig(), Random(1))
        assertFalse(s.onChatHeard("m1", false, now))
        assertTrue(drain(s, 30_000).isEmpty())
    }

    @Test
    fun chatReceiptsAreBatchedIntoOneFrame() {
        val s = ReceiptScheduler(ReceiptConfig(chat = true), Random(1))
        assertTrue(s.onChatHeard("m1", false, now))
        now += 3_000
        assertTrue(s.onChatHeard("m2", false, now))
        now += 3_000
        assertTrue(s.onChatHeard("m3", false, now))
        val sent = drain(s, 15_000)
        assertEquals(1, sent.size)
        assertEquals(listOf("m1", "m2", "m3").map { ReceiptMessage.shortId(it) }, sent.single().ids)
        assertEquals(ReceiptKind.CHAT_DELIVERED, sent.single().kind)
        // Chat receipts never carry the position or callsign.
        assertNull(sent.single().callsign)
        assertNull(sent.single().latE7)
    }

    @Test
    fun chatWindowIsWaitedOut() {
        val s = ReceiptScheduler(ReceiptConfig(chat = true), Random(1))
        s.onChatHeard("m1", false, now)
        assertTrue(drain(s, 7_900).isEmpty())
        assertEquals(1, drain(s, 4_200).size)
    }

    @Test
    fun oneReceiptPerMessageAndOneMoreForTheAuthorsResend() {
        val s = ReceiptScheduler(ReceiptConfig(chat = true), Random(1))
        assertTrue(s.onChatHeard("m1", false, now))
        assertEquals(1, drain(s, 13_000).size)
        // Another copy (relayed, or seen again): nothing.
        assertFalse(s.onChatHeard("m1", false, now))
        // The author sent it again itself, so it missed the receipt: one more.
        now += 60_000
        assertTrue(s.onChatHeard("m1", true, now))
        assertEquals(1, drain(s, 13_000).size)
        now += 60_000
        assertFalse(s.onChatHeard("m1", true, now))
    }

    @Test
    fun chatReceiptsAreRateLimited() {
        val config = ReceiptConfig(chat = true)
        val s = ReceiptScheduler(config, Random(1))
        // 40 messages heard as fast as they come: at most 16 ids per frame, 15 s apart.
        for (i in 1..40) s.onChatHeard("m$i", false, now)
        val times = ArrayList<Long>()
        val ids = ArrayList<Int>()
        val end = now + 60_000
        while (now < end) {
            now += 250
            for (r in s.due(now, null, null, null)) {
                times += now
                ids += r.ids
                assertTrue(r.ids.size <= ReceiptMessage.MAX_IDS)
            }
        }
        assertEquals(3, times.size)
        assertEquals(40, ids.toSet().size)
        for (i in 1 until times.size) assertTrue(times[i] - times[i - 1] >= config.chatMinGapMs)
    }

    @Test
    fun chatBudgetPerTenMinutes() {
        val config = ReceiptConfig(chat = true)
        val s = ReceiptScheduler(config, Random(1))
        val times = ArrayList<Long>()
        val start = now
        var n = 0
        while (now < start + 10 * 60_000L) {
            // A new message every 10 s: more than the budget would allow one frame each.
            if ((now - start) % 10_000 == 0L) s.onChatHeard("m${n++}", false, now)
            if (s.due(now, null, null, null).isNotEmpty()) times += now
            now += 500
        }
        assertEquals(config.chatBudgetPer10Min, times.size)
    }

    @Test
    fun staleChatReceiptsAreDropped() {
        val s = ReceiptScheduler(ReceiptConfig(chat = true, chatBudgetPer10Min = 1), Random(1))
        s.onChatHeard("m1", false, now)
        assertEquals(1, drain(s, 13_000).size)
        s.onChatHeard("m2", false, now)
        // The budget holds m2 back for ten minutes, longer than a receipt is worth waiting for.
        assertTrue(drain(s, 11 * 60_000L, step = 5_000).isEmpty())
        assertEquals(0, s.pending)
    }
}
