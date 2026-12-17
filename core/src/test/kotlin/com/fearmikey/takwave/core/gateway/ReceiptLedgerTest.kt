// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.EmergencyKind
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.ReceiptKind
import com.fearmikey.takwave.core.codec.ReceiptMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptLedgerTest {
    private val alert = EmergencyMessage("ANDROID-00000000000000a1-9-1-1", "ANDROID-00000000000000a1", EmergencyKind.RING_THE_BELL, "A-Alert", "A", 1, 2)
    private fun chat(id: String) = ChatMessage(id, "ANDROID-00000000000000a1", "A", ChatMessage.ALL_CHAT_ROOMS, ChatMessage.ALL_CHAT_ROOMS, "text $id")

    @Test
    fun compassAndDistance() {
        assertEquals(listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW", "N"), listOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0, 359.0).map { ReceiptLedger.compass(it) })
        assertEquals("N", ReceiptLedger.compass(22.4))
        assertEquals("NE", ReceiptLedger.compass(22.5))
        assertEquals("850 m", ReceiptLedger.distanceText(850.4))
        assertEquals("2.3 km", ReceiptLedger.distanceText(2_349.0))
        assertEquals("123 km", ReceiptLedger.distanceText(123_456.0))
    }

    @Test
    fun receiptsForOtherStationsTrafficAreIgnored() {
        val l = ReceiptLedger()
        l.onOwnChatSent(chat("mine"), 0)
        // Short ids of someone else's alert and chat message: nothing matches.
        val other = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(ReceiptMessage.shortId("theirs")))
        assertTrue(l.onReceipt(other, "N0BBB", listOf(alert), null, null, 10).isEmpty())
        val otherAlert = ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(ReceiptMessage.shortId("ANDROID-00000000000000b2-9-1-1")))
        assertTrue(l.onReceipt(otherAlert, "N0BBB", listOf(alert), null, null, 10).isEmpty())
        // An alert-heard receipt never matches a chat message with the same id, nor the other way round.
        val crossed = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(ReceiptMessage.shortId(alert.uid)))
        assertTrue(l.onReceipt(crossed, "N0BBB", listOf(alert), null, null, 10).isEmpty())
        assertTrue(l.chatDeliveries(10).single().deliveredTo.isEmpty())
    }

    @Test
    fun oneReceiptCanConfirmSeveralMessages() {
        val l = ReceiptLedger()
        for (i in 1..3) l.onOwnChatSent(chat("m$i"), i * 1000L)
        val r = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf("m1", "m3", "x").map { ReceiptMessage.shortId(it) })
        val notices = l.onReceipt(r, "N0BBB", emptyList(), "BRAVO", null, 5000)
        assertEquals(2, notices.size)
        assertEquals("BRAVO (N0BBB) received your message \"text m1\"", notices[0].text)
        // Newest first.
        assertEquals(listOf(listOf("N0BBB"), emptyList(), listOf("N0BBB")), l.chatDeliveries(5000).map { it.deliveredTo })
    }

    @Test
    fun ownChatsAreForgottenAfterThreeHours() {
        val l = ReceiptLedger()
        l.onOwnChatSent(chat("m1"), 0)
        val r = ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(ReceiptMessage.shortId("m1")))
        assertTrue(l.onReceipt(r, "N0BBB", emptyList(), null, null, 3 * 60 * 60_000L + 1).isEmpty())
        assertTrue(l.chatDeliveries(3 * 60 * 60_000L + 1).isEmpty())
    }

    @Test
    fun canceledAlertsAreNotConfirmed() {
        val l = ReceiptLedger()
        val r = ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(ReceiptMessage.shortId(alert.uid)))
        assertTrue(l.onReceipt(r, "N0BBB", listOf(alert.copy(kind = EmergencyKind.CANCEL)), null, null, 10).isEmpty())
        assertEquals("N0BBB heard your Ring The Bell", l.onReceipt(r, "N0BBB", listOf(alert), null, null, 10).single().text)
        assertEquals(1, l.alertHeardBy(listOf(alert)).getValue(alert.uid).size)
        assertTrue(l.alertHeardBy(emptyList()).isEmpty())
    }
}
