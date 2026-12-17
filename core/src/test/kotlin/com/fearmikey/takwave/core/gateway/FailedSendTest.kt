// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.ax25.Ax25Address
import com.fearmikey.takwave.core.ax25.Ax25Frame
import com.fearmikey.takwave.core.codec.DecodeResult
import com.fearmikey.takwave.core.codec.MarkerMessage
import com.fearmikey.takwave.core.codec.PacketCodec
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.cot.CotParser
import com.fearmikey.takwave.core.sched.FakeClock
import com.fearmikey.takwave.core.sched.RepeatConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** What happens to traffic when the transport cannot send it (link down, channel never clear, audio error). */
class FailedSendTest {
    private val clock = FakeClock()

    private fun station(call: String, config: RepeatConfig = RepeatConfig()) =
        Gateway(clock, Ax25Address(call), repeatConfig = config, random = Random(1))

    private val a = station("N0AAA")
    private val b = station("N0BBB")
    private val c = station("N0CCC")

    private fun golden(name: String): String =
        javaClass.getResourceAsStream("/cot/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }.trimEnd()

    /** Everything [g] has to send, each counted as gone out. */
    private fun drain(g: Gateway): List<TxItem> = generateSequence { g.nextFrame()?.also { g.onSent(it) } }.toList()

    private fun pliFrom(g: Gateway, n: Int): ByteArray {
        assertTrue(g.enqueue(PliMessage("ANDROID-000000000000000$n", "S$n", "a-f-G-U-C", 415_000_000 + n, -713_000_000)))
        return drain(g).single().frame
    }

    private fun seqOf(item: TxItem): Int? = (PacketCodec().decode(Ax25Frame.decode(item.frame)!!.info) as DecodeResult.Ok).seq

    @Test
    fun chatWhoseSendFailedIsSentLater() {
        a.onClientEvent(golden("chat_all_atak.xml"))
        val first = a.nextFrame()!!
        assertTrue("kept for another try", a.onSendFailed(first))
        assertEquals(1, a.queueDepth)
        val retry = a.nextFrame()!!
        assertEquals(first.message, retry.message)
        assertEquals(1, retry.attempts)
        a.onSent(retry)
        assertEquals(0, a.queueDepth)
    }

    @Test
    fun retriedChatArrives() {
        a.onClientEvent(golden("chat_all_atak.xml"))
        a.onSendFailed(a.nextFrame()!!)
        clock.advance(30_000)
        val retry = drain(a).single()
        assertEquals(TxKind.NEW, retry.kind)
        assertEquals("Rally at <CP2> & hold", CotParser.parse(b.onRfFrame(retry.frame).xml!!)!!.remarks)
    }

    @Test
    fun failedSendDoesNotCountStationsAsHavingTheMessage() {
        // B is in range when the chat is first tried, but that try never reached the air.
        a.onRfFrame(pliFrom(b, 2))
        a.onClientEvent(golden("chat_all_atak.xml"))
        a.onSendFailed(a.nextFrame()!!)
        assertEquals("nothing held for a repeat before it went out", 0, a.heldCount)
        val sent = drain(a).single()
        assertEquals(1, a.heldCount)
        assertNotNull(b.onRfFrame(sent.frame).xml)
    }

    @Test
    fun retryKeepsTheOriginalAgeLimit() {
        a.onClientEvent(golden("chat_all_atak.xml"))
        clock.advance(60_000)
        assertTrue(a.onSendFailed(a.nextFrame()!!))
        clock.advance(61_000) // 121 s after the client sent it
        assertNull(a.nextFrame())
        assertEquals(1, a.queueDropped)
    }

    @Test
    fun givesUpAfterRepeatedFailures() {
        a.onClientEvent(golden("chat_all_atak.xml"))
        var tries = 0
        while (true) {
            val item = a.nextFrame() ?: break
            tries++
            if (!a.onSendFailed(item)) break
        }
        assertEquals(Gateway.MAX_SEND_ATTEMPTS, tries)
        assertEquals(0, a.queueDepth)
        assertNull(a.nextFrame())
    }

    @Test
    fun newerVersionQueuedMeanwhileWinsOverTheFailedOne() {
        val v1 = MarkerMessage("marker-1", "b-m-p-s-m", "CP1", 415_000_000, -713_000_000)
        assertTrue(a.enqueue(v1))
        val item = a.nextFrame()!!
        // The user moves the marker while the first version is still on its way out.
        val v2 = v1.copy(latE7 = 415_100_000)
        assertTrue(a.enqueue(v2))
        a.onSendFailed(item)
        val out = drain(a)
        assertEquals(listOf(v2), out.map { it.message })
    }

    @Test
    fun failedPositionReportDoesNotUseUpACounterValue() {
        assertTrue(a.enqueue(PliMessage("ANDROID-0000000000000001", "S1", "a-f-G-U-C", 415_000_000, -713_000_000)))
        val first = a.nextFrame()!!
        assertEquals(0, seqOf(first))
        a.onSendFailed(first)
        val again = drain(a).single()
        assertEquals("receivers would count a report that was never sent as missed", 0, seqOf(again))
    }

    @Test
    fun failedRelayIsTriedAgain() {
        val relay = station("N0RLY", RepeatConfig(relay = true))
        a.onClientEvent(golden("chat_all_atak.xml"))
        assertNotNull(relay.onRfFrame(drain(a).single().frame).xml)
        clock.advance(10_000)
        val first = relay.nextFrame()!!
        assertEquals(TxKind.RELAY, first.kind)
        assertTrue(relay.onSendFailed(first))
        assertNull("not retried in a tight loop", relay.nextFrame())
        clock.advance(Gateway.REPEAT_RETRY_MS)
        val again = relay.nextFrame()!!
        assertEquals(TxKind.RELAY, again.kind)
        relay.onSent(again)
        assertNotNull(c.onRfFrame(again.frame).xml)
        // Once it went out, the stations that were there are not sent it again.
        clock.advance(5 * 60_000)
        assertEquals(0, drain(relay).size)
    }

    @Test
    fun pollFrameStillCountsTheFrameAsSent() {
        a.onRfFrame(pliFrom(b, 2))
        a.onClientEvent(golden("chat_all_atak.xml"))
        assertNotNull(a.pollFrame())
        assertEquals(1, a.heldCount)
        assertFalse(a.queueDepth > 0)
    }
}
