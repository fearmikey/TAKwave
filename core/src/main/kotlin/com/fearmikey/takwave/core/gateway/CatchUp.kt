// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.gateway

import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.MarkerMessage
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.codec.TakMessage
import com.fearmikey.takwave.core.cot.CotBuilder

/**
 * The picture heard on the air so far, so a TAK client that connects late gets it at once, as it
 * would from a TAK server, instead of an empty map until every station reports again. This
 * covers ATAK starting after TAKwave, ATAK reconnecting after a link drop, and a second client
 * joining.
 *
 * Kept per uid, newest version only:
 * - **Positions** until the stale time they were delivered with (three report intervals). They
 *   are rebuilt with their original times, so a catch-up never makes a position look fresher
 *   than it is.
 * - **Markers** for [markerKeepMs] (the seen-cache's 3 hours by default). Their stale time counts
 *   from the catch-up, as it counts from arrival when first delivered (`<archive/>` keeps them).
 * - **Emergency alerts** until canceled or stale, with the stale time from when the alert was
 *   last heard.
 *
 * Chat is not replayed: whether ATAK drops a GeoChat message it already has is not verified
 * (docs/TODO.md), and a conversation full of doubled lines is worse than a missed line that store
 * and forward can still bring back. Not thread-safe; [Gateway] guards it.
 */
class CatchUp(
    private val markerKeepMs: Long = DEFAULT_MARKER_KEEP_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private class Entry(val message: TakMessage, val originMs: Long, val deliveredMs: Long)

    private val positions = LinkedHashMap<String, Entry>()
    private val markers = LinkedHashMap<String, Entry>()
    private val alerts = LinkedHashMap<String, Entry>()

    /** Number of events held, for tests and the log. */
    val size: Int get() = positions.size + markers.size + alerts.size

    /**
     * Records a message that was just delivered to the TAK clients. [originMs] is when its author
     * sent it (earlier than [nowMs] for a repeat), on this station's clock.
     */
    fun onDelivered(message: TakMessage, originMs: Long, nowMs: Long) {
        when (message) {
            is PliMessage -> put(positions, message.uid, Entry(message, originMs, nowMs))
            is MarkerMessage -> put(markers, message.uid, Entry(message, originMs, nowMs))
            is EmergencyMessage ->
                if (message.active) put(alerts, message.uid, Entry(message, originMs, nowMs)) else alerts.remove(message.uid)
            else -> {}
        }
    }

    /**
     * CoT XML for everything still current, oldest first so the newest version wins if a client
     * applies them in order, at most [limit] events (the newest are kept).
     */
    fun events(nowMs: Long, limit: Int = DEFAULT_LIMIT): List<String> {
        expire(nowMs)
        val all = ArrayList<Pair<Long, String>>(size)
        for (e in positions.values) all += e.deliveredMs to CotBuilder.pli(e.message as PliMessage, e.deliveredMs)
        for (e in markers.values) all += e.deliveredMs to CotBuilder.marker(e.message as MarkerMessage, nowMs, e.originMs)
        for (e in alerts.values) all += e.deliveredMs to CotBuilder.emergency(e.message as EmergencyMessage, e.deliveredMs, e.originMs)
        all.sortBy { it.first }
        return all.takeLast(limit.coerceAtLeast(0)).map { it.second }
    }

    private fun expire(nowMs: Long) {
        positions.values.removeIf { e ->
            val interval = (e.message as PliMessage).intervalS?.let { it * 3000L } ?: CotBuilder.DEFAULT_STALE_MS
            nowMs >= e.deliveredMs + interval
        }
        markers.values.removeIf { nowMs - it.deliveredMs > markerKeepMs }
        alerts.values.removeIf { nowMs >= it.deliveredMs + CotBuilder.EMERGENCY_STALE_MS }
    }

    private fun put(map: LinkedHashMap<String, Entry>, uid: String, entry: Entry) {
        // Re-inserting moves the uid to the end, so the eldest entry is always first.
        map.remove(uid)
        map[uid] = entry
        while (map.size > maxEntries) map.remove(map.keys.first())
    }

    companion object {
        const val DEFAULT_MARKER_KEEP_MS = 3 * 60 * 60_000L
        const val DEFAULT_MAX_ENTRIES = 256

        /**
         * Most events sent to one client at connect. Leaves room in the server's per-client
         * queue (256) for live traffic, so a catch-up can never get a client disconnected.
         */
        const val DEFAULT_LIMIT = 128
    }
}
