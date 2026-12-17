// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.ax25.Ax25Address
import com.fearmikey.takwave.core.ax25.Ax25Frame
import com.fearmikey.takwave.core.codec.AeadAlgorithm
import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.DecodeResult
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.PacketCodec
import com.fearmikey.takwave.core.codec.PayloadCrypto
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.codec.ReceiptKind
import com.fearmikey.takwave.core.codec.ReceiptMessage
import com.fearmikey.takwave.core.cot.CotParser
import com.fearmikey.takwave.core.sched.FakeClock
import com.fearmikey.takwave.core.sched.ReceiptConfig
import com.fearmikey.takwave.core.sched.RepeatConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class ReceiptGatewayTest {
    private val clock = FakeClock()
    private val codec = PacketCodec()
    private val chatOn = ReceiptConfig(chat = true)

    private fun station(
        call: String,
        receipts: ReceiptConfig = ReceiptConfig(),
        repeat: RepeatConfig = RepeatConfig(),
        codec: PacketCodec = PacketCodec(),
    ) = Gateway(clock, Ax25Address(call), codec, repeatConfig = repeat, random = Random(5), receiptConfig = receipts)

    private fun golden(name: String): String =
        javaClass.getResourceAsStream("/cot/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }.trimEnd()

    private val alertUid = "ANDROID-589520ccfcd20f01-9-1-1"
    private val bravoUid = "ANDROID-00112233445566ff"

    /** A local TAK client of [g] reports its own position. */
    private fun clientPli(g: Gateway, uid: String, callsign: String, lat: String, lon: String) {
        val xml = golden("pli_atak.xml").replace("ANDROID-589520ccfcd20f01", uid).replace("NOVA", callsign)
            .replace("41.5012345", lat).replace("-71.3098765", lon)
        assertTrue(g.onClientEvent(xml).acceptedForRf)
    }

    private fun drain(g: Gateway): List<TxItem> = generateSequence { g.pollFrame() }.toList()

    /** Runs the clock for [ms], collecting everything [g] sends. */
    private fun run(g: Gateway, ms: Long): List<TxItem> {
        val out = ArrayList<TxItem>()
        val end = clock.now + ms
        while (clock.now < end) {
            clock.advance(250)
            out += drain(g)
        }
        return out
    }

    private fun receipts(items: List<TxItem>): List<TxItem> = items.filter { it.message is ReceiptMessage }

    private fun decoded(item: TxItem): DecodeResult.Ok = codec.decode(Ax25Frame.decode(item.frame)!!.info) as DecodeResult.Ok

    /** A with its client NOVA raising a 911 alert; returns the alert frame. */
    private fun raiseAlert(a: Gateway): ByteArray {
        clientPli(a, "ANDROID-589520ccfcd20f01", "NOVA", "41.5012345", "-71.3098765")
        assertTrue(a.onClientEvent(golden("emergency_911_atak.xml")).acceptedForRf)
        return drain(a).first { it.message is EmergencyMessage }.frame
    }

    /** B with its client BRAVO, about 3 km north-east of A. */
    private fun bravo(receipts: ReceiptConfig = ReceiptConfig(), codec: PacketCodec = PacketCodec()): Gateway =
        station("N0BBB", receipts, codec = codec).also {
            clientPli(it, bravoUid, "BRAVO", "41.5212345", "-71.2848765")
            drain(it)
        }

    @Test
    fun aHeardAlertIsConfirmedOnceAndTheAuthorIsTold() {
        val a = station("N0AAA")
        val b = bravo()
        val alert = raiseAlert(a)
        assertNotNull(b.onRfFrame(alert).xml)
        assertTrue("never at once", drain(b).isEmpty())
        val sent = receipts(run(b, 7_000))
        assertEquals(1, sent.size)
        val r = decoded(sent.single()).message as ReceiptMessage
        assertEquals(ReceiptKind.ALERT_HEARD, r.kind)
        assertEquals(listOf(ReceiptMessage.shortId(alertUid)), r.ids)
        assertEquals("BRAVO", r.callsign)
        assertEquals(415_212_345, r.latE7)
        assertEquals(-712_848_765, r.lonE7)
        assertEquals("N0BBB", Ax25Frame.decode(sent.single().frame)!!.source.toString())

        val atA = a.onRfFrame(sent.single().frame)
        assertNull(atA.xml)
        assertEquals(RxKind.DELIVERED, atA.kind)
        val notice = atA.notices.single()
        assertEquals("BRAVO (N0BBB) heard your 911 Alert, 3.0 km NE", notice.text)
        // ATAK gets it as a GeoChat line in All Chat Rooms from \"TAKwave\".
        val cot = CotParser.parse(notice.xml!!)!!
        assertEquals("b-t-f", cot.type)
        assertEquals(notice.text, cot.remarks)
        assertEquals(ChatMessage.ALL_CHAT_ROOMS, cot.chat!!.chatroom)
        assertEquals("TAKwave", cot.chat!!.senderCallsign)
        assertTrue(cot.fromRf)
        assertEquals(41.5212345, cot.lat, 1e-7)
        val heardBy = a.alertHeardBy()[alertUid]!!.single()
        assertEquals("N0BBB", heardBy.station)
        assertEquals("BRAVO", heardBy.takCallsign)
        assertEquals(41.5212345, heardBy.lat!!, 1e-7)

        // The same receipt again tells A nothing new, and A never answers a receipt.
        clock.advance(10_000)
        assertTrue(a.onRfFrame(sent.single().frame).notices.isEmpty())
        assertTrue(receipts(run(a, 60_000)).isEmpty())
        // The author's repeats get no more receipts.
        for (i in 1..4) {
            clock.advance(30_000)
            for (item in drain(a)) b.onRfFrame(item.frame)
        }
        assertTrue(receipts(run(b, 10_000)).isEmpty())
        assertEquals(1, a.alertHeardBy()[alertUid]!!.size)
    }

    @Test
    fun withoutPositionTheNoticeSaysOnlyWho() {
        val a = station("N0AAA")
        val c = station("N0CCC")
        val alert = raiseAlert(a)
        c.onRfFrame(alert)
        val r = receipts(run(c, 7_000)).single()
        assertNull((decoded(r).message as ReceiptMessage).callsign)
        assertEquals("N0CCC heard your 911 Alert", a.onRfFrame(r.frame).notices.single().text)
    }

    @Test
    fun cancelForgetsWhoHeardAndARaiseIsConfirmedAgain() {
        val a = station("N0AAA")
        val b = bravo()
        b.onRfFrame(raiseAlert(a))
        a.onRfFrame(receipts(run(b, 7_000)).single().frame)
        assertEquals(1, a.alertHeardBy().size)
        assertTrue(a.onClientEvent(golden("emergency_cancel_atak.xml")).acceptedForRf)
        assertTrue(a.alertHeardBy().isEmpty())
        val cancel = drain(a).first { it.message is EmergencyMessage }
        b.onRfFrame(cancel.frame)
        assertTrue(receipts(run(b, 10_000)).isEmpty())
        // Raised again.
        clock.advance(60_000)
        drain(a)
        assertTrue(a.onClientEvent(golden("emergency_911_atak.xml")).acceptedForRf)
        b.onRfFrame(drain(a).first { it.message is EmergencyMessage }.frame)
        val again = receipts(run(b, 7_000)).single()
        assertEquals("BRAVO (N0BBB) heard your 911 Alert, 3.0 km NE", a.onRfFrame(again.frame).notices.single().text)
    }

    @Test
    fun relayedCopiesAreConfirmedOnceAndOwnAlertsNever() {
        val a = station("N0AAA")
        val relay = station("N0RLY", repeat = RepeatConfig(relay = true))
        val b = bravo()
        val alert = raiseAlert(a)
        relay.onRfFrame(alert)
        val relayOut = run(relay, 11_000)
        val relayed = relayOut.first { it.kind == TxKind.RELAY }
        // The relay heard the alert straight from A, so it confirms it like anyone else.
        assertEquals(1, receipts(relayOut).size)
        // B first hears the relayed copy, then the author.
        assertNotNull(b.onRfFrame(relayed.frame).xml)
        b.onRfFrame(alert)
        // A hears its own alert relayed back: never a receipt for its own alert.
        a.onRfFrame(relayed.frame)
        assertEquals(1, receipts(run(b, 7_000)).size)
        assertTrue(receipts(run(a, 7_000)).isEmpty())
    }

    @Test
    fun receiptsAreNeverRelayedOrHeld() {
        val a = station("N0AAA")
        val relay = station("N0RLY", ReceiptConfig.OFF, RepeatConfig(relay = true))
        val b = bravo()
        b.onRfFrame(raiseAlert(a))
        val r = receipts(run(b, 7_000)).single()
        assertEquals("receipt with nothing new for this station", relay.onRfFrame(r.frame).note)
        assertEquals(0, relay.heldCount)
        assertTrue(run(relay, 15 * 60_000L).isEmpty())
        // A receipt carrying a hop count is dropped: receipts are never relayed.
        val info = codec.encode(decoded(r).message, hops = 1, ageS = 3)
        val forged = Ax25Frame(Gateway.DESTINATION, Ax25Address("N0RLY"), info).encode()
        val out = a.onRfFrame(forged)
        assertTrue(out.note!!.contains("never relayed"))
        assertTrue(out.notices.isEmpty())
        assertTrue(a.alertHeardBy().isEmpty())
    }

    @Test
    fun noReceiptAcrossDifferentProtection() {
        val a = station("N0AAA")
        val key = PayloadCrypto.fromPassphrase("correct horse battery staple".toCharArray(), AeadAlgorithm.AES_GCM)
        val b = bravo(codec = PacketCodec(key))
        // B encrypts, A's alert is clear: B shows it but does not answer with something A cannot read.
        assertNotNull(b.onRfFrame(raiseAlert(a)).xml)
        assertTrue(receipts(run(b, 10_000)).isEmpty())
    }

    @Test
    fun encryptedStationsConfirmEachOther() {
        val key = PayloadCrypto.fromPassphrase("correct horse battery staple".toCharArray(), AeadAlgorithm.AES_GCM)
        val a = station("N0AAA", codec = PacketCodec(key))
        val b = bravo(codec = PacketCodec(key))
        b.onRfFrame(raiseAlert(a))
        val r = receipts(run(b, 7_000)).single()
        assertTrue((PacketCodec(key).decode(Ax25Frame.decode(r.frame)!!.info) as DecodeResult.Ok).encrypted)
        assertEquals(1, a.onRfFrame(r.frame).notices.size)
    }

    // ---- Chat ----

    private fun chatFrom(a: Gateway, name: String = "chat_all_atak.xml"): TxItem {
        assertTrue(a.onClientEvent(golden(name)).acceptedForRf)
        return drain(a).first { it.message is ChatMessage }
    }

    @Test
    fun chatReceiptsAreOptIn() {
        val a = station("N0AAA")
        val b = bravo()
        assertNotNull(b.onRfFrame(chatFrom(a).frame).xml)
        assertTrue(receipts(run(b, 30_000)).isEmpty())
    }

    @Test
    fun chatToEveryoneIsConfirmedAndAtakIsToldItWasDelivered() {
        val a = station("N0AAA")
        val b = bravo(chatOn)
        val chat = chatFrom(a)
        val msgId = (chat.message as ChatMessage).messageId
        b.onRfFrame(chat.frame)
        val r = receipts(run(b, 13_000)).single()
        val receipt = decoded(r).message as ReceiptMessage
        assertEquals(ReceiptKind.CHAT_DELIVERED, receipt.kind)
        assertEquals(listOf(ReceiptMessage.shortId(msgId)), receipt.ids)
        // 8 bytes of payload: an AX.25 frame of 26 bytes.
        assertEquals(8, Ax25Frame.decode(r.frame)!!.info.size)

        val notice = a.onRfFrame(r.frame).notices.single()
        assertEquals("N0BBB received your message \"Rally at <CP2> & hold\"", notice.text)
        val cot = CotParser.parse(notice.xml!!)!!
        assertEquals("b-t-f-d", cot.type)
        assertEquals(msgId, cot.uid)
        assertEquals(listOf("N0BBB"), a.chatDeliveries().single { it.messageId == msgId }.deliveredTo)
    }

    @Test
    fun identicalReceiptsFromTwoStationsBothCount() {
        val a = station("N0AAA")
        val b = bravo(chatOn)
        val c = station("N0CCC", chatOn)
        val chat = chatFrom(a)
        b.onRfFrame(chat.frame)
        c.onRfFrame(chat.frame)
        val rb = receipts(run(b, 13_000)).single()
        val rc = receipts(run(c, 13_000)).single()
        assertTrue(Ax25Frame.decode(rb.frame)!!.info.contentEquals(Ax25Frame.decode(rc.frame)!!.info))
        val nb = a.onRfFrame(rb.frame).notices.single()
        val nc = a.onRfFrame(rc.frame).notices.single()
        assertNotNull(nb.xml)
        // ATAK marks a message delivered once; the second station shows in the log and on Status only.
        assertNull(nc.xml)
        assertEquals(listOf("N0BBB", "N0CCC"), a.chatDeliveries().single().deliveredTo)
    }

    @Test
    fun onlyChatForEveryoneOrForALocalClientIsConfirmed() {
        val a = station("N0AAA")
        // The direct message goes to ANDROID-00112233445566ff: BRAVO's uid.
        val b = bravo(chatOn)
        val c = station("N0CCC", chatOn).also { clientPli(it, "ANDROID-00000000000000cc", "CHARLIE", "41.4", "-71.3"); drain(it) }
        val dm = chatFrom(a, "chat_direct_atak.xml")
        b.onRfFrame(dm.frame)
        c.onRfFrame(dm.frame)
        assertEquals(1, receipts(run(b, 13_000)).size)
        assertTrue(receipts(run(c, 13_000)).isEmpty())
    }

    @Test
    fun ownChatComingBackIsNeverConfirmed() {
        val relay = station("N0RLY", repeat = RepeatConfig(relay = true))
        val b = bravo(chatOn)
        // BRAVO's own client writes in All Chat Rooms as ANDROID-589520ccfcd20f01 here.
        val own = chatFrom(b)
        relay.onRfFrame(own.frame)
        val relayed = run(relay, 11_000).first { it.kind == TxKind.RELAY }
        assertNull(b.onRfFrame(relayed.frame).xml)
        assertTrue(receipts(run(b, 30_000)).isEmpty())
    }

    @Test
    fun aRelayedChatIsConfirmedOnceAndTheAuthorsResendOnceMore() {
        val a = station("N0AAA")
        val relay = station("N0RLY", repeat = RepeatConfig(relay = true))
        val b = bravo(chatOn)
        val chat = chatFrom(a)
        relay.onRfFrame(chat.frame)
        val relayed = run(relay, 11_000).first { it.kind == TxKind.RELAY }
        b.onRfFrame(relayed.frame)
        b.onRfFrame(chat.frame)
        assertEquals(1, receipts(run(b, 13_000)).size)
        // A repeats it itself (A never heard the receipt): B confirms once more.
        a.onRfFrame(pliOf(b))
        val resend = run(a, 3 * 60_000L).first { it.kind == TxKind.RESEND }
        b.onRfFrame(resend.frame)
        assertEquals(1, receipts(run(b, 30_000)).size)
    }

    /** A position report from [g] sent right now (ahead of any receipt it is still collecting), as a frame. */
    private fun pliOf(g: Gateway): ByteArray {
        assertTrue(g.enqueue(PliMessage(bravoUid, "BRAVO", "a-f-G-U-C", 415_212_345, -712_848_765)))
        return g.pollFrame()!!.also { assertTrue(it.message is PliMessage) }.frame
    }

    // ---- Store and forward ----

    @Test
    fun withoutReceiptsAStationThatHadTheMessageIsSentItAgain() {
        val a = station("N0AAA")
        val b = bravo()
        // Nobody was heard yet when A sent its chat; B received it but stayed silent.
        b.onRfFrame(chatFrom(a).frame)
        a.onRfFrame(pliOf(b))
        assertEquals(1, run(a, 3 * 60_000L).count { it.kind == TxKind.RESEND })
    }

    @Test
    fun aStationThatConfirmedIsNotSentItAgain() {
        val a = station("N0AAA")
        val b = bravo(chatOn)
        b.onRfFrame(chatFrom(a).frame)
        a.onRfFrame(receipts(run(b, 13_000)).single().frame)
        a.onRfFrame(pliOf(b))
        assertTrue(run(a, 10 * 60_000L).none { it.kind == TxKind.RESEND })
    }

    @Test
    fun aReceiptCallsOffARepeatThatWasOnlyForItsSender() {
        val a = station("N0AAA")
        val b = bravo(chatOn)
        val chat = chatFrom(a)
        b.onRfFrame(chat.frame)
        // B's position report reaches A first: a re-send is due (two minutes after the first send)...
        a.onRfFrame(pliOf(b))
        val receipt = receipts(run(b, 13_000)).single()
        // ...and B's receipt arrives before it went out.
        a.onRfFrame(receipt.frame)
        assertTrue(run(a, 10 * 60_000L).none { it.kind == TxKind.RESEND })
    }

    @Test
    fun aRelayDoesNotRepeatToAStationThatConfirmed() {
        val a = station("N0AAA")
        val relay = station("N0RLY", repeat = RepeatConfig(relay = true))
        val b = bravo(chatOn)
        val chat = chatFrom(a)
        relay.onRfFrame(chat.frame)
        b.onRfFrame(chat.frame)
        assertEquals(1, run(relay, 11_000).count { it.kind == TxKind.RELAY })
        relay.onRfFrame(receipts(run(b, 13_000)).single().frame)
        relay.onRfFrame(pliOf(b))
        assertTrue(run(relay, 10 * 60_000L).none { it.kind == TxKind.RELAY })
    }
}
