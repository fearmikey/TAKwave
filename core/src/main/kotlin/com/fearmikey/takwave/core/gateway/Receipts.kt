// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.ReceiptKind
import com.fearmikey.takwave.core.codec.ReceiptMessage
import com.fearmikey.takwave.core.cot.CotBuilder
import com.fearmikey.takwave.core.sched.Geo
import java.util.Locale

/** A station that confirmed hearing one of this station's alerts. */
data class AlertHeardBy(
    /** The AX.25 address of the station that sent the receipt. */
    val station: String,
    /** Its TAK callsign, from the receipt or from what it reported earlier, if known. */
    val takCallsign: String?,
    val lat: Double?,
    val lon: Double?,
    val atMs: Long,
) {
    /** "BRAVO (N0BBB)", or just the address when the TAK callsign is unknown. */
    val name: String get() = if (takCallsign.isNullOrEmpty()) station else "$takCallsign ($station)"
}

/** One of this station's own chat messages and the stations that confirmed receiving it. */
data class ChatDelivery(
    val messageId: String,
    val roomName: String,
    val text: String,
    val sentMs: Long,
    /** AX.25 addresses of the stations that confirmed it, in the order they did. */
    val deliveredTo: List<String>,
)

/**
 * Something a receipt told this station: a line for the packet log and, when there is one, CoT for
 * the TAK clients (a GeoChat line for a heard alert, a delivered receipt for a chat message).
 */
data class ReceiptNotice(val text: String, val xml: String?)

/**
 * The author's side of receipts: matches receipts heard on the air against this station's own
 * alerts and chat messages and remembers who confirmed what, for the packet log, the Status
 * screen and the TAK clients. Short ids are matched only against this station's own traffic, so
 * a receipt meant for another station is ignored (DECISIONS 173). The caller serializes access.
 */
class ReceiptLedger(private val chatTtlMs: Long = 3 * 60 * 60_000L, private val maxChats: Int = 64) {
    /** Alert uid -> stations that confirmed it since it was raised. */
    private val alertHeard = LinkedHashMap<String, MutableList<AlertHeardBy>>()
    private val chats = LinkedHashMap<String, Chat>()
    private var noticeSeq = 0L

    private class Chat(val message: ChatMessage, val shortId: Int, val sentMs: Long) {
        val deliveredTo = ArrayList<String>()
    }

    /** This station just sent its own chat [message] for the first time. */
    fun onOwnChatSent(message: ChatMessage, nowMs: Long) {
        if (chats.containsKey(message.messageId)) return
        chats[message.messageId] = Chat(message, ReceiptMessage.shortId(message.messageId), nowMs)
        prune(nowMs)
    }

    /** A local TAK client canceled its alert [uid]: who heard it is forgotten, a new raising starts over. */
    fun onOwnAlertCanceled(uid: String) {
        alertHeard.remove(uid)
    }

    /**
     * Applies [receipt] from station [from] (its AX.25 address). [ownAlerts] are the alerts this
     * station is sending now, [knownCallsign] the TAK callsign [from] reported earlier, and
     * [localPosition] this station's own position, for distance and direction. Returns what is
     * new: a notice for every alert or chat message [from] confirmed for the first time.
     */
    fun onReceipt(
        receipt: ReceiptMessage,
        from: String,
        ownAlerts: List<EmergencyMessage>,
        knownCallsign: String?,
        localPosition: Pair<Double, Double>?,
        nowMs: Long,
    ): List<ReceiptNotice> {
        val ids = receipt.ids.toHashSet()
        return when (receipt.kind) {
            ReceiptKind.ALERT_HEARD -> ownAlerts.filter { it.active && ReceiptMessage.shortId(it.uid) in ids }.mapNotNull { alert ->
                val list = alertHeard.getOrPut(alert.uid) { ArrayList() }
                if (list.any { it.station == from }) return@mapNotNull null
                val by = AlertHeardBy(
                    station = from,
                    takCallsign = receipt.callsign?.takeIf { it.isNotEmpty() } ?: knownCallsign,
                    lat = receipt.latE7?.let { it / 1e7 },
                    lon = receipt.lonE7?.let { it / 1e7 },
                    atMs = nowMs,
                )
                list.add(by)
                val text = alertHeardText(by, alert, localPosition)
                ReceiptNotice(text, alertNoticeCot(text, by, nowMs))
            }
            ReceiptKind.CHAT_DELIVERED -> {
                prune(nowMs)
                chats.values.filter { it.shortId in ids && from !in it.deliveredTo }.map { c ->
                    c.deliveredTo.add(from)
                    val who = knownCallsign?.takeIf { it.isNotEmpty() }?.let { "$it ($from)" } ?: from
                    val text = "$who received your message \"${snippet(c.message.text)}\""
                    // ATAK marks a message delivered once; later stations only show in the log and on Status.
                    val xml = if (c.deliveredTo.size == 1) CotBuilder.chatDelivered(c.message, receiver = who, nowMs = nowMs) else null
                    ReceiptNotice(text, xml)
                }
            }
        }
    }

    /** Who heard each of [ownAlerts], by alert uid; alerts nobody confirmed yet are left out. */
    fun alertHeardBy(ownAlerts: List<EmergencyMessage>): Map<String, List<AlertHeardBy>> {
        val active = ownAlerts.filter { it.active }.mapTo(HashSet()) { it.uid }
        alertHeard.keys.retainAll(active)
        return alertHeard.filterValues { it.isNotEmpty() }.mapValues { it.value.toList() }
    }

    /** This station's chat messages of the last three hours, newest first, with who confirmed them. */
    fun chatDeliveries(nowMs: Long): List<ChatDelivery> {
        prune(nowMs)
        return chats.values.reversed().map { ChatDelivery(it.message.messageId, it.message.roomName, it.message.text, it.sentMs, it.deliveredTo.toList()) }
    }

    private fun prune(nowMs: Long) {
        chats.values.removeIf { nowMs - it.sentMs > chatTtlMs }
        while (chats.size > maxChats) chats.remove(chats.keys.first())
    }

    /** A GeoChat line in All Chat Rooms from "TAKwave", at the position of the station that heard the alert. */
    private fun alertNoticeCot(text: String, by: AlertHeardBy, nowMs: Long): String {
        val id = "takwave-receipt-${nowMs.toString(36)}-${noticeSeq++}"
        val m = ChatMessage(id, NOTICE_SENDER_UID, NOTICE_SENDER, ChatMessage.ALL_CHAT_ROOMS, ChatMessage.ALL_CHAT_ROOMS, text)
        return CotBuilder.chat(m, nowMs, by.lat, by.lon)
    }

    companion object {
        /** Sender of the GeoChat lines that report receipts to the TAK clients. */
        const val NOTICE_SENDER = "TAKwave"
        const val NOTICE_SENDER_UID = "TAKWAVE-RECEIPTS"

        /** "BRAVO (N0BBB) heard your 911 Alert, 2.3 km NE". */
        fun alertHeardText(by: AlertHeardBy, alert: EmergencyMessage, localPosition: Pair<Double, Double>?): String {
            val where = whereText(localPosition, by.lat, by.lon)?.let { ", $it" } ?: ""
            return "${by.name} heard your ${alert.kind.label}$where"
        }

        /** "2.3 km NE" from [local] to [lat]/[lon], or null when either position is unknown. */
        fun whereText(local: Pair<Double, Double>?, lat: Double?, lon: Double?): String? {
            if (local == null || lat == null || lon == null) return null
            val d = Geo.distanceM(local.first, local.second, lat, lon)
            return "${distanceText(d)} ${compass(Geo.bearingDeg(local.first, local.second, lat, lon))}"
        }

        fun distanceText(m: Double): String = when {
            m < 1_000 -> "${m.toInt()} m"
            m < 100_000 -> String.format(Locale.ROOT, "%.1f km", m / 1000)
            else -> "${(m / 1000).toInt()} km"
        }

        /** Eight-point compass direction for a bearing in degrees. */
        fun compass(bearingDeg: Double): String {
            val points = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
            return points[(((bearingDeg % 360 + 360) % 360 + 22.5) / 45).toInt() % 8]
        }

        private fun snippet(s: String): String = if (s.length <= 40) s else s.take(39) + "…"
    }
}
