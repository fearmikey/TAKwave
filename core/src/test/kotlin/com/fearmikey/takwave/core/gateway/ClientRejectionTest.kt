// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.ax25.Ax25Address
import com.fearmikey.takwave.core.sched.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which refused client events are worth showing the operator, and how often. */
class ClientRejectionTest {
    private val clock = FakeClock()

    private fun golden(name: String): String =
        javaClass.getResourceAsStream("/cot/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }.trimEnd()

    @Test
    fun unusableEventsAreMarkedRejected() {
        val g = Gateway(clock, Ax25Address("N0AAA"))
        val bad = g.onClientEvent("<event uid=\"x\" type=\"a-f-G\"><point lat=\"91\" lon=\"0\"/></event>")
        assertTrue(bad.rejected)
        assertEquals(Gateway.MALFORMED_NOTE, bad.note)
        assertTrue(g.onClientEvent("<event><unclosed").rejected)
        // A GeoChat without its chat details cannot be sent.
        val chat = golden("chat_all_atak.xml").replace(Regex("<__chat[\\s\\S]*?</__chat>"), "").replace(Regex("<__chat [^>]*/>"), "")
        val incomplete = g.onClientEvent(chat)
        assertEquals("incomplete GeoChat event", incomplete.note)
        assertTrue(incomplete.rejected)
    }

    @Test
    fun routineFilteringIsNotReported() {
        val g = Gateway(clock, Ax25Address("N0AAA"))
        val point = "<point lat=\"41.5\" lon=\"-71.3\" hae=\"0\" ce=\"9\" le=\"9\"/>"
        val ping = g.onClientEvent("<event version=\"2.0\" uid=\"p\" type=\"t-x-c-t\" how=\"h-g-i-g-o\" time=\"2026-01-01T00:00:00Z\" start=\"2026-01-01T00:00:00Z\" stale=\"2026-01-01T00:01:00Z\">$point</event>")
        assertFalse(ping.rejected)
        val other = g.onClientEvent("<event version=\"2.0\" uid=\"r1\" type=\"b-m-r\" how=\"h-e\" time=\"2026-01-01T00:00:00Z\" start=\"2026-01-01T00:00:00Z\" stale=\"2026-01-01T00:01:00Z\">$point</event>")
        assertFalse(other.note, other.rejected)
        val ok = g.onClientEvent(golden("chat_all_atak.xml"))
        assertTrue(ok.acceptedForRf)
        assertFalse(ok.rejected)
        assertNull(ok.note)
    }

    @Test
    fun noCallsignAndFullQueueAreRejected() {
        val unconfigured = Gateway(clock, null)
        val noCall = unconfigured.onClientEvent(golden("chat_all_atak.xml"))
        assertTrue(noCall.rejected)

        val tiny = Gateway(clock, Ax25Address("N0AAA"), queueSize = 1)
        assertTrue(tiny.onClientEvent(golden("chat_all_atak.xml")).acceptedForRf)
        // A marker cannot push queued chat out.
        val full = tiny.onClientEvent(golden("marker_spot_atak.xml"))
        assertEquals("transmit queue full", full.note)
        assertTrue(full.rejected)
    }

    @Test
    fun throttleShowsEachReasonAtMostOncePerWindow() {
        val t = NoteThrottle(windowMs = 10_000)
        assertEquals(0, t.admit("bad xml", 0))
        assertNull(t.admit("bad xml", 1_000))
        assertNull(t.admit("bad xml", 9_999))
        // A different reason is not held back by the first.
        assertEquals(0, t.admit("queue full", 2_000))
        // After the window: shown again, with the count held back meanwhile.
        assertEquals(2, t.admit("bad xml", 10_000))
        assertNull(t.admit("bad xml", 10_001))
        assertEquals(1, t.admit("bad xml", 25_000))
    }

    @Test
    fun throttleForgetsTheOldestReasonWhenFull() {
        val t = NoteThrottle(windowMs = 10_000, maxKeys = 2)
        t.admit("a", 0)
        t.admit("b", 0)
        t.admit("c", 0)
        // "a" was forgotten, so it is shown again at once.
        assertEquals(0, t.admit("a", 1))
        assertNull(t.admit("c", 1))
    }
}
