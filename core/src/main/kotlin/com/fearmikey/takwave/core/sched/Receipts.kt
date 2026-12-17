// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.sched

import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.ReceiptKind
import com.fearmikey.takwave.core.codec.ReceiptMessage

/**
 * When this station sends receipts (PROTOCOL.md 4.6). Every limit exists to keep receipts a small
 * fraction of a 1200 baud channel.
 */
data class ReceiptConfig(
    /** Tell the author of an emergency alert that this station heard it. On by default. */
    val alerts: Boolean = true,
    /** Tell the author of a chat message (All Chat Rooms or to a local client) that it arrived. Off by default. */
    val chat: Boolean = false,
    /** An alert receipt waits this long plus up to [alertJitterMs] at random, so the stations that heard one alert do not all key up at once. */
    val alertDelayMs: Long = 1_000L,
    val alertJitterMs: Int = 5_000,
    /**
     * A station that has not heard an alert for this long sends a new receipt when it hears it
     * again (it was out of range; the author learns it is back). Shorter than this, one receipt per
     * alert until the alert is canceled and raised again.
     */
    val alertForgetMs: Long = 10 * 60_000L,
    /** Chat receipts are collected this long (plus up to [chatJitterMs]) after the first one is due, then sent as one frame. */
    val chatWindowMs: Long = 8_000L,
    val chatJitterMs: Int = 4_000,
    /** Shortest time between two chat receipt frames from this station. */
    val chatMinGapMs: Long = 15_000L,
    /** Most chat receipt frames this station sends in any ten minutes. */
    val chatBudgetPer10Min: Int = 12,
    /** A chat receipt that could not go out within this long is dropped. */
    val chatMaxWaitMs: Long = 5 * 60_000L,
) {
    companion object {
        /** No receipts at all. */
        val OFF = ReceiptConfig(alerts = false, chat = false)
    }
}

/**
 * Decides which receipts this station sends and when. It only ever answers traffic heard on RF:
 * never this station's own messages, never a receipt, an alert once per raising, a chat message
 * once (and once more if its author sends it again itself, which means the first receipt was
 * lost). The caller serializes access (the Gateway lock).
 */
class ReceiptScheduler(config: ReceiptConfig = ReceiptConfig(), private val random: java.util.Random = java.util.Random()) {
    /** Can change while running (DECISIONS 176); switching a kind off drops its receipts not yet sent. */
    var config: ReceiptConfig = config
        set(value) {
            field = value
            if (!value.alerts) {
                pendingAlerts.clear()
                alertDueAtMs = null
            }
            if (!value.chat) {
                pendingChat.clear()
                chatDueAtMs = null
            }
        }

    /** Alert uid -> when it was last heard. An alert in here has had its receipt. */
    private val alertsAnswered = LinkedHashMap<String, Long>()
    private val pendingAlerts = LinkedHashSet<Int>()
    private var alertDueAtMs: Long? = null

    /** Chat message id -> how many receipts this station sent (or queued) for it. */
    private val chatAnswered = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > MAX_TRACKED
    }
    /** Short id -> when it became pending, in arrival order. */
    private val pendingChat = LinkedHashMap<Int, Long>()
    private var chatDueAtMs: Long? = null
    private var lastChatSentMs: Long? = null
    private val chatSentTimes = ArrayDeque<Long>()

    /** Receipts waiting to be sent. */
    val pending: Int get() = pendingAlerts.size + pendingChat.size

    /**
     * An emergency alert (or cancel) from another station was heard. Returns true when a receipt
     * was scheduled for it.
     */
    fun onAlertHeard(alert: EmergencyMessage, nowMs: Long): Boolean {
        alertsAnswered.entries.removeIf { nowMs - it.value > config.alertForgetMs }
        if (!alert.active) {
            // Raised again after this, it gets a new receipt.
            alertsAnswered.remove(alert.uid)
            pendingAlerts.remove(ReceiptMessage.shortId(alert.uid))
            if (pendingAlerts.isEmpty()) alertDueAtMs = null
            return false
        }
        val known = alertsAnswered.containsKey(alert.uid)
        alertsAnswered[alert.uid] = nowMs
        if (known || !config.alerts) return false
        if (alertsAnswered.size > MAX_TRACKED) alertsAnswered.remove(alertsAnswered.keys.first())
        if (pendingAlerts.size >= ReceiptMessage.MAX_IDS) return false
        pendingAlerts.add(ReceiptMessage.shortId(alert.uid))
        if (alertDueAtMs == null) alertDueAtMs = nowMs + config.alertDelayMs + random.nextInt(config.alertJitterMs.coerceAtLeast(1))
        return true
    }

    /**
     * A chat message for everyone or for a local client was heard. [authorResend] is true for a
     * copy its author sent again itself (hop count 0 with an age), which means the author did not
     * hear the first receipt. Returns true when a receipt was scheduled.
     */
    fun onChatHeard(messageId: String, authorResend: Boolean, nowMs: Long): Boolean {
        if (!config.chat) return false
        val sent = chatAnswered[messageId] ?: 0
        val allowed = if (authorResend) MAX_CHAT_RECEIPTS else 1
        if (sent >= allowed) return false
        if (pendingChat.size >= MAX_PENDING_CHAT) return false
        val id = ReceiptMessage.shortId(messageId)
        if (pendingChat.containsKey(id)) return false
        chatAnswered[messageId] = sent + 1
        pendingChat[id] = nowMs
        if (chatDueAtMs == null) chatDueAtMs = nowMs + config.chatWindowMs + random.nextInt(config.chatJitterMs.coerceAtLeast(1))
        return true
    }

    /**
     * Receipts to send now. [callsign] and [latE7]/[lonE7] describe this station (its TAK
     * client's callsign and position); alert receipts carry them when known.
     */
    fun due(nowMs: Long, callsign: String?, latE7: Int?, lonE7: Int?): List<ReceiptMessage> {
        val out = ArrayList<ReceiptMessage>(2)
        val alertDue = alertDueAtMs
        if (alertDue != null && nowMs >= alertDue && pendingAlerts.isNotEmpty()) {
            val pos = latE7 != null && lonE7 != null
            out.add(ReceiptMessage(ReceiptKind.ALERT_HEARD, pendingAlerts.toList(), callsign?.takeIf { it.isNotEmpty() }, latE7.takeIf { pos }, lonE7.takeIf { pos }))
            pendingAlerts.clear()
            alertDueAtMs = null
        }
        chatDue(nowMs)?.let { out.add(it) }
        return out
    }

    private fun chatDue(nowMs: Long): ReceiptMessage? {
        pendingChat.entries.removeIf { nowMs - it.value > config.chatMaxWaitMs }
        if (pendingChat.isEmpty()) {
            chatDueAtMs = null
            return null
        }
        val due = chatDueAtMs ?: return null
        if (nowMs < due) return null
        while (chatSentTimes.isNotEmpty() && nowMs - chatSentTimes.first() > BUDGET_WINDOW_MS) chatSentTimes.removeFirst()
        val gapUntil = (lastChatSentMs ?: Long.MIN_VALUE / 2) + config.chatMinGapMs
        val budgetUntil = if (chatSentTimes.size >= config.chatBudgetPer10Min) chatSentTimes.first() + BUDGET_WINDOW_MS + 1 else Long.MIN_VALUE
        val notBefore = maxOf(gapUntil, budgetUntil)
        if (nowMs < notBefore) {
            chatDueAtMs = notBefore
            return null
        }
        val ids = pendingChat.keys.take(ReceiptMessage.MAX_IDS)
        for (id in ids) pendingChat.remove(id)
        lastChatSentMs = nowMs
        chatSentTimes.addLast(nowMs)
        chatDueAtMs = if (pendingChat.isEmpty()) null else nowMs + config.chatMinGapMs
        return ReceiptMessage(ReceiptKind.CHAT_DELIVERED, ids)
    }

    companion object {
        const val BUDGET_WINDOW_MS = 10 * 60_000L
        /** A chat message gets at most this many receipts from one station: the first, and one for its author's own re-send. */
        const val MAX_CHAT_RECEIPTS = 2
        private const val MAX_PENDING_CHAT = 64
        private const val MAX_TRACKED = 512
    }
}
