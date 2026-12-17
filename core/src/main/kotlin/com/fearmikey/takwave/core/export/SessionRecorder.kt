// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.export

import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.MarkerMessage
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.codec.ReceiptMessage
import com.fearmikey.takwave.core.gateway.RfOutcome
import kotlin.math.abs

/** One position with the time it was heard (this station's clock). */
data class TrackPoint(val timeMs: Long, val lat: Double, val lon: Double)

/** A station heard during the session, with its recent positions in time order. */
data class StationTrack(
    /** AX.25 address, or this station's callsign for the own track. */
    val station: String,
    val takCallsign: String?,
    val firstHeardMs: Long,
    val lastHeardMs: Long,
    /** TAKwave packets heard from it, repeats included; 0 for the own track. */
    val packets: Int,
    val points: List<TrackPoint>,
    /** Older points dropped to stay within [SessionRecorder.maxPointsPerStation]. */
    val droppedPoints: Int = 0,
) {
    /** "N0AAA-1 (ALPHA)", or just the address when no TAK callsign is known. */
    val label: String get() = if (takCallsign.isNullOrEmpty()) station else "$station ($takCallsign)"
}

enum class WaypointKind { MARKER, ALERT }

/** A marker or emergency alert position heard on the air. */
data class Waypoint(
    val kind: WaypointKind,
    val name: String,
    /** The station it was heard from: a relay when [relayed]. */
    val from: String,
    /** True for a store-and-forward copy passed on by [from] for another station. */
    val relayed: Boolean,
    val timeMs: Long,
    /** Seconds between the author sending it and this copy; 0 for a first transmission. */
    val ageS: Int,
    val lat: Double,
    val lon: Double,
)

/** Everything an after-action export needs; it holds no settings and no key material. */
data class SessionSnapshot(
    /** When the gateway session started, or null when none ran since the app started. */
    val startedMs: Long?,
    val exportedMs: Long,
    /** This station's own track, or null when its position was never known. */
    val own: StationTrack?,
    /** Stations heard, most recently heard first. */
    val stations: List<StationTrack>,
    val waypoints: List<Waypoint>,
    val maxPointsPerStation: Int,
)

/**
 * Records what was heard on the air during one gateway session, for the after-action export
 * (GPX, KML). Memory is bounded: at most [maxStations] stations (the least recently heard one
 * is forgotten first), [maxPointsPerStation] positions per station and for the own track (the
 * oldest are dropped first), and [maxWaypoints] markers and alerts. Worst case is about
 * 129 x 500 points of ~40 bytes, under 3 MB.
 *
 * It sees only decoded messages, never settings or keys. Thread-safe.
 */
class SessionRecorder(
    val maxPointsPerStation: Int = DEFAULT_MAX_POINTS,
    val maxStations: Int = DEFAULT_MAX_STATIONS,
    val maxWaypoints: Int = DEFAULT_MAX_WAYPOINTS,
) {
    private class Station(val station: String, val firstHeardMs: Long) {
        var takCallsign: String? = null
        var lastHeardMs = firstHeardMs
        var packets = 0
        val points = ArrayDeque<TrackPoint>()
        var dropped = 0

        fun snapshot() = StationTrack(station, takCallsign, firstHeardMs, lastHeardMs, packets, points.toList(), dropped)
    }

    private var startedMs: Long? = null
    private var ownCallsign: String? = null
    private var own: Station? = null
    private val stations = HashMap<String, Station>()
    private val waypoints = LinkedHashMap<String, Waypoint>()

    /** Starts a new session: forgets everything recorded so far. */
    @Synchronized
    fun reset(nowMs: Long, ownCallsign: String?) {
        startedMs = nowMs
        this.ownCallsign = ownCallsign?.takeIf { it.isNotBlank() }
        own = null
        stations.clear()
        waypoints.clear()
    }

    /** Records one frame's outcome from [com.fearmikey.takwave.core.gateway.Gateway.onRfFrame]. */
    @Synchronized
    fun onRfOutcome(outcome: RfOutcome, nowMs: Long) {
        val message = outcome.message ?: return
        val src = outcome.source ?: return
        val relayed = outcome.relayed
        val st = station(src, nowMs)
        st.lastHeardMs = nowMs
        st.packets++
        // A relayed copy describes another station, so it says nothing about the relay's own name or place.
        if (!relayed) {
            when (message) {
                is PliMessage -> st.takCallsign = message.callsign.ifEmpty { st.takCallsign }
                is ChatMessage -> if (st.takCallsign == null) st.takCallsign = message.senderCallsign.ifEmpty { null }
                is EmergencyMessage -> if (st.takCallsign == null) st.takCallsign = message.text.ifEmpty { null }
                is MarkerMessage -> {}
                // An alert receipt names the station that heard the alert and where it was (receipts are never relayed).
                is ReceiptMessage -> {
                    if (st.takCallsign == null) st.takCallsign = message.callsign?.ifEmpty { null }
                    val lat = message.latE7
                    val lon = message.lonE7
                    if (lat != null && lon != null) addPoint(st, TrackPoint(nowMs, lat / 1e7, lon / 1e7))
                }
            }
        }
        // Repeats of something already received add no new position.
        if (outcome.xml == null) return
        when (message) {
            is PliMessage -> if (!relayed) addPoint(st, TrackPoint(nowMs, message.lat, message.lon))
            is MarkerMessage -> addWaypoint(
                message.uid,
                Waypoint(WaypointKind.MARKER, message.name.ifEmpty { "Marker" }, src, relayed, nowMs, outcome.ageS, message.lat, message.lon),
            )
            is EmergencyMessage -> {
                val hasPosition = message.latE7 != 0 || message.lonE7 != 0
                if (message.active && hasPosition) {
                    val who = message.text.ifEmpty { message.callsign }
                    addWaypoint(
                        message.uid,
                        Waypoint(WaypointKind.ALERT, "${message.kind.label}: $who", src, relayed, nowMs, outcome.ageS, message.lat, message.lon),
                    )
                    if (!relayed) addPoint(st, TrackPoint(nowMs, message.lat, message.lon))
                }
            }
            is ChatMessage, is ReceiptMessage -> {}
        }
    }

    /**
     * Records this station's own position. A point is added when it moved or, standing still,
     * every [OWN_STILL_INTERVAL_MS]; the gateway reports its position far more often than that.
     */
    @Synchronized
    fun onOwnPosition(lat: Double, lon: Double, nowMs: Long) {
        if (!valid(lat, lon)) return
        val o = own ?: Station(ownCallsign ?: OWN_NAME, nowMs).also { own = it }
        val last = o.points.lastOrNull()
        val moved = last == null || abs(last.lat - lat) > MOVE_DEG || abs(last.lon - lon) > MOVE_DEG
        if (!moved && nowMs - last!!.timeMs < OWN_STILL_INTERVAL_MS) return
        o.lastHeardMs = nowMs
        addPoint(o, TrackPoint(nowMs, lat, lon))
    }

    @Synchronized
    fun snapshot(nowMs: Long): SessionSnapshot = SessionSnapshot(
        startedMs = startedMs,
        exportedMs = nowMs,
        own = own?.snapshot(),
        stations = stations.values.sortedByDescending { it.lastHeardMs }.map { it.snapshot() },
        waypoints = waypoints.values.toList(),
        maxPointsPerStation = maxPointsPerStation,
    )

    private fun station(src: String, nowMs: Long): Station {
        stations[src]?.let { return it }
        if (stations.size >= maxStations) {
            stations.values.minByOrNull { it.lastHeardMs }?.let { stations.remove(it.station) }
        }
        return Station(src, nowMs).also { stations[src] = it }
    }

    private fun addPoint(st: Station, p: TrackPoint) {
        if (!valid(p.lat, p.lon)) return
        st.points.addLast(p)
        while (st.points.size > maxPointsPerStation) {
            st.points.removeFirst()
            st.dropped++
        }
    }

    private fun addWaypoint(key: String, w: Waypoint) {
        if (!valid(w.lat, w.lon)) return
        // Re-inserting moves it to the newest end, so the oldest is the one dropped at the cap.
        waypoints.remove(key)
        waypoints[key] = w
        while (waypoints.size > maxWaypoints) waypoints.remove(waypoints.keys.first())
    }

    private fun valid(lat: Double, lon: Double) = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    companion object {
        const val DEFAULT_MAX_POINTS = 500
        const val DEFAULT_MAX_STATIONS = 128
        const val DEFAULT_MAX_WAYPOINTS = 200
        /** A standing-still own position is recorded this often. */
        const val OWN_STILL_INTERVAL_MS = 5 * 60_000L
        /** Name of the own track when no callsign is set. */
        const val OWN_NAME = "This station"
        /** About a meter: smaller changes are GNSS jitter, not movement. */
        private const val MOVE_DEG = 0.00001
    }
}
