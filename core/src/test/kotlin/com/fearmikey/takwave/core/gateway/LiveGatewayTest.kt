// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.ax25.Ax25Address
import com.fearmikey.takwave.core.sched.FakeClock
import com.fearmikey.takwave.core.sched.PliConfig
import com.fearmikey.takwave.core.sched.RepeatConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/** [Gateway.reconfigure]: PLI and store-and-forward settings changed while it runs (DECISIONS 176). */
class LiveGatewayTest {
    private val clock = FakeClock()

    private fun golden(name: String): String =
        javaClass.getResourceAsStream("/cot/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }.trimEnd()

    @Test
    fun theNextPliFollowsANewIntervalWithoutARestart() {
        val gw = Gateway(clock, Ax25Address("N0AAA"), pliConfig = PliConfig(baseIntervalS = 60))
        gw.onClientEvent(golden("pli_atak.xml"))
        assertNotNull(gw.pollFrame())
        clock.advance(20_000)
        gw.onClientEvent(golden("pli_atak.xml"))
        assertNull("60 s interval: not yet", gw.pollFrame())

        gw.reconfigure(PliConfig(baseIntervalS = 20, minIntervalS = 5), RepeatConfig())
        assertNotNull("20 s interval: due now", gw.pollFrame())
    }

    @Test
    fun switchingRelayOffDropsWhatWasHeldForRelaying() {
        val relay = Gateway(clock, Ax25Address("N0RLY"), repeatConfig = RepeatConfig(relay = true), random = Random(1))
        val author = Gateway(clock, Ax25Address("N0AAA"))
        author.onClientEvent(golden("chat_all_atak.xml"))
        relay.onRfFrame(author.pollFrame()!!.frame)
        assertEquals(1, relay.heldCount)

        assertEquals(1, relay.reconfigure(PliConfig(), RepeatConfig(relay = false)))
        assertEquals(0, relay.heldCount)
        clock.advance(60_000)
        assertNull(relay.pollFrame())
    }
}
