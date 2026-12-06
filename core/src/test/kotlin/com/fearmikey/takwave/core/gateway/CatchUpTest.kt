// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.ax25.Ax25Address
import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.EmergencyKind
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.MarkerMessage
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.cot.CotBuilder
import com.fearmikey.takwave.core.cot.CotParser
import com.fearmikey.takwave.core.sched.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchUpTest {
    private val t0 = 1_000_000L

    private fun pli(uid: String, latE7: Int = 415_000_000, intervalS: Int? = 60) =
        PliMessage(uid, "NOVA", "a-f-G-U-C", latE7, -713_000_000, intervalS = intervalS)

    private fun marker(uid: String, name: String = "Spot") =
        MarkerMessage(uid, "b-m-p-s-m", name, 415_000_000, -713_000_000)

    private fun alert(uid: String, kind: EmergencyKind = EmergencyKind.ALERT_911) =
        EmergencyMessage(uid, "ANDROID-1", kind, "NOVA", "NOVA", 415_000_000, -713_000_000)

    private fun uids(xml: List<String>) = xml.map { CotParser.parse(it)!!.uid }

    @Test
    fun positionKeepsItsOriginalTimesAndExpiresAtItsStaleTime() {
        val c = CatchUp()
        c.onDelivered(pli("ANDROID-1"), t0, t0)
        val later = c.events(t0 + 60_000)
        assertEquals(1, later.size)
        val event = CotParser.parse(later[0])!!
        // A catch-up never makes a position look fresher than it was when it arrived.
        assertEquals(t0, event.timeMs)
        assertEquals(t0 + 180_000, event.staleMs)
        assertTrue(event.fromRf)
        assertEquals(0, c.events(t0 + 180_000).size)
    }

    @Test
    fun positionWithoutIntervalUsesTheDefaultStaleTime() {
        val c = CatchUp()
        c.onDelivered(pli("ANDROID-1", intervalS = null), t0, t0)
        assertEquals(1, c.events(t0 + CotBuilder.DEFAULT_STALE_MS - 1).size)
        assertEquals(0, c.events(t0 + CotBuilder.DEFAULT_STALE_MS).size)
    }

    @Test
    fun onlyTheNewestVersionOfEachUidIsKept() {
        val c = CatchUp()
        c.onDelivered(pli("ANDROID-1", latE7 = 410_000_000), t0, t0)
        c.onDelivered(pli("ANDROID-1", latE7 = 420_000_000), t0 + 1000, t0 + 1000)
        c.onDelivered(marker("m-1", "Old name"), t0, t0)
        c.onDelivered(marker("m-1", "New name"), t0 + 1000, t0 + 1000)
        val events = c.events(t0 + 2000).map { CotParser.parse(it)!! }
        assertEquals(2, events.size)
        assertEquals(42.0, events.first { it.uid == "ANDROID-1" }.lat, 1e-7)
        assertEquals("New name", events.first { it.uid == "m-1" }.callsign)
    }

    @Test
    fun markerStaysForTheKeepTimeAndIsNotStaleWhenSent() {
        val c = CatchUp(markerKeepMs = 60 * 60_000L)
        c.onDelivered(marker("m-1"), t0 - 5000, t0)
        val now = t0 + 30 * 60_000L
        val event = CotParser.parse(c.events(now).single())!!
        // Written when the author sent it; stale counts from the catch-up, as from arrival.
        assertEquals(t0 - 5000, event.timeMs)
        assertEquals(now + CotBuilder.DEFAULT_STALE_MS, event.staleMs)
        assertEquals(0, c.events(t0 + 60 * 60_000L + 1).size)
    }

    @Test
    fun alertIsReplayedUntilCanceledOrStale() {
        val c = CatchUp()
        c.onDelivered(alert("ANDROID-1-9-1-1"), t0, t0)
        assertEquals(listOf("ANDROID-1-9-1-1"), uids(c.events(t0 + 1000)))
        c.onDelivered(alert("ANDROID-1-9-1-1", EmergencyKind.CANCEL), t0 + 2000, t0 + 2000)
        assertEquals(0, c.events(t0 + 3000).size)

        c.onDelivered(alert("ANDROID-2-9-1-1"), t0, t0)
        assertEquals(1, c.events(t0 + CotBuilder.EMERGENCY_STALE_MS - 1).size)
        assertEquals(0, c.events(t0 + CotBuilder.EMERGENCY_STALE_MS).size)
    }

    @Test
    fun chatIsNotReplayed() {
        val c = CatchUp()
        c.onDelivered(ChatMessage("msg-1", "ANDROID-1", "NOVA", "All Chat Rooms", "All Chat Rooms", "hello"), t0, t0)
        assertEquals(0, c.size)
    }

    @Test
    fun limitKeepsTheNewestAndOrderIsOldestFirst() {
        val c = CatchUp()
        for (i in 1..10) c.onDelivered(marker("m-$i"), t0 + i, t0 + i)
        assertEquals(listOf("m-8", "m-9", "m-10"), uids(c.events(t0 + 100, limit = 3)))
        assertEquals(10, c.events(t0 + 100).size)
    }

    @Test
    fun eachKindIsCapped() {
        val c = CatchUp(maxEntries = 4)
        for (i in 1..6) c.onDelivered(marker("m-$i"), t0 + i, t0 + i)
        assertEquals(listOf("m-3", "m-4", "m-5", "m-6"), uids(c.events(t0 + 100)))
    }

    @Test
    fun gatewayCollectsWhatItDeliveredFromTheAir() {
        val clock = FakeClock()
        val a = Gateway(clock, Ax25Address("N0AAA", 1))
        val b = Gateway(clock, Ax25Address("N0BBB", 2))
        fun golden(name: String) = javaClass.getResourceAsStream("/cot/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }
        fun sendAll() { for (item in generateSequence { a.pollFrame() }) b.onRfFrame(item.frame) }

        a.onClientEvent(golden("pli_atak.xml"))
        a.onClientEvent(golden("marker_spot_atak.xml"))
        a.onClientEvent(golden("chat_all_atak.xml"))
        sendAll()
        val types = b.catchUpEvents().map { CotParser.parse(it)!!.type }
        assertEquals(2, types.size)
        assertTrue(types.any { it.startsWith("a-f-") })
        assertTrue(types.none { it == "b-t-f" })
        // Nothing heard, nothing to catch up on; and a station's own traffic is not included.
        assertEquals(0, a.catchUpEvents().size)

        // After three report intervals the position is stale and only the marker is left.
        clock.advance(181_000)
        assertEquals(1, b.catchUpEvents().size)
    }
}
