// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.io

import com.fearmikey.takwave.core.ax25.Ax25Address
import com.fearmikey.takwave.core.ax25.Ax25Frame
import com.fearmikey.takwave.core.sched.SlotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/** [SoftModemTransport.reconfigure]: the next transmission uses the new level, timing and limits. */
class LiveModemTest {
    private class RecordingSink : AudioSink {
        val transmissions = CopyOnWriteArrayList<ShortArray>()
        override fun begin() {}
        override fun write(samples: ShortArray, offset: Int, length: Int) {
            transmissions.add(samples.copyOfRange(offset, offset + length))
        }
        override fun drain() {}
        override fun abort() {}
    }

    private object Silence : AudioSource {
        override fun read(buffer: ShortArray, offset: Int, length: Int): Int {
            Thread.sleep(2)
            buffer.fill(0, offset, offset + length)
            return length
        }
        override fun close() {}
    }

    private val frame = Ax25Frame(Ax25Address("TAKWV"), Ax25Address("N0CALL"), ByteArray(20)).encode()
    private val fast = ModemConfig(txDelayMs = 100, txTailMs = 10, amplitude = 0.5, slotTimeMs = 1, persistence = 255)

    private fun peak(a: ShortArray) = a.maxOf { abs(it.toInt()) }

    private fun modem(sink: AudioSink) = SoftModemTransport(Silence, sink, NoPtt, fast).also { it.start { } }

    @Test
    fun theNextFrameUsesTheNewLevelAndTxDelay() {
        val sink = RecordingSink()
        val m = modem(sink)
        try {
            assertTrue(m.send(frame))
            m.reconfigure(fast.copy(amplitude = 0.9, txDelayMs = 500))
            assertEquals(0.9, m.config.amplitude, 0.0)
            assertTrue(m.send(frame))
            val (first, second) = sink.transmissions
            assertTrue("level ${peak(first)} -> ${peak(second)}", peak(second) > peak(first) * 1.6)
            // 400 ms more preamble at 48 kHz-ish sample rates is well over 10000 samples.
            assertTrue("length ${first.size} -> ${second.size}", second.size - first.size > 10_000)
        } finally {
            m.close()
        }
    }

    @Test
    fun aShorterTxTimeoutRefusesTheNextLongTransmission() {
        val m = modem(RecordingSink())
        try {
            m.reconfigure(fast.copy(txDelayMs = 2_000, txTimeoutMs = 1_000))
            assertFalse(m.send(frame))
            assertTrue(m.lastError!!, m.lastError!!.contains("exceeds the TX timeout of 1000 ms"))
        } finally {
            m.close()
        }
    }

    @Test
    fun timeSlotsCanBeSwitchedOnAndOff() {
        val sink = RecordingSink()
        val m = modem(sink)
        try {
            // One slot of one: always this station's turn, so sending still works with slots on.
            m.reconfigure(fast.copy(slots = SlotConfig(slotMs = 5_000, slotCount = 1, slotIndex = 0, guardMs = 0)))
            assertTrue(m.send(frame))
            m.reconfigure(fast)
            assertTrue(m.send(frame))
            assertEquals(2, sink.transmissions.size)
        } finally {
            m.close()
        }
    }
}
