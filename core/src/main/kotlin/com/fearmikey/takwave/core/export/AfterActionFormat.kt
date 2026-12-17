// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.export

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** One packet log line, as plain values, so the CSV writer needs nothing from Android. */
data class LogRecord(
    val timeMs: Long,
    /** RX, TX, INFO or ERROR. */
    val kind: String,
    val summary: String,
    val size: Int,
    val hex: String?,
)

/**
 * Pure writers for the after-action export: GPX 1.1 and KML 2.2 from a [SessionSnapshot], and
 * the packet log as CSV (RFC 4180, CRLF line ends). Times are UTC, ISO 8601, whole seconds.
 * Everything is built in memory from data already on the phone; nothing is fetched.
 */
object AfterActionFormat {
    const val CSV_HEADER = "time_utc,kind,station,copy,summary,bytes,hex"

    private val ISO = DateTimeFormatter.ISO_INSTANT

    fun isoTime(ms: Long): String = ISO.format(Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS))

    /**
     * Escapes text for XML content and attributes. Characters XML 1.0 cannot carry at all
     * (control characters, unpaired surrogates) become U+FFFD: callsigns and marker names come
     * off the air and may contain anything.
     */
    fun xmlEscape(s: String): String {
        val out = StringBuilder(s.length + 16)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '&' -> out.append("&amp;")
                c == '<' -> out.append("&lt;")
                c == '>' -> out.append("&gt;")
                c == '"' -> out.append("&quot;")
                c == '\'' -> out.append("&apos;")
                c == '\t' || c == '\n' || c == '\r' -> out.append(c)
                c < ' ' || c == '\uFFFE' || c == '\uFFFF' -> out.append('\uFFFD')
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    out.append(c).append(s[i + 1])
                    i++
                }
                Character.isSurrogate(c) -> out.append('\uFFFD')
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    /**
     * One CSV field: quoted when it holds a comma, quote or line break, with quotes doubled.
     * Text a spreadsheet would run as a formula (starting with = + - @ or a tab) gets a leading
     * apostrophe, since summaries carry text received from other stations.
     */
    fun csvField(s: String): String {
        val safe = if (s.isNotEmpty() && s[0] in "=+-@\t\r") "'$s" else s
        val needsQuotes = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
    }

    /**
     * Which kind of copy a log line is: "relayed" (received, passed on by another station for
     * its author), "relay" (this station passed it on), "resend" (this station repeated its own
     * message, store and forward), or empty. Read from the markers the engine writes into the
     * summary.
     */
    fun copyKind(kind: String, summary: String): String = when {
        kind == "RX" && summary.contains("[relayed]") -> "relayed"
        kind == "TX" && summary.startsWith("[relay] ") -> "relay"
        kind == "TX" && summary.startsWith("[resend] ") -> "resend"
        else -> ""
    }

    /** The station a received line came from (the summary starts with "SOURCE: "), or empty. */
    private fun logStation(r: LogRecord): String {
        if (r.kind != "RX") return ""
        val i = r.summary.indexOf(": ")
        if (i <= 0) return ""
        val s = r.summary.substring(0, i)
        return if (s == "?" || s.contains(' ')) "" else s
    }

    fun packetLogCsv(records: List<LogRecord>): String {
        val sb = StringBuilder(CSV_HEADER).append("\r\n")
        for (r in records) {
            sb.append(csvField(isoTime(r.timeMs))).append(',')
                .append(csvField(r.kind)).append(',')
                .append(csvField(logStation(r))).append(',')
                .append(copyKind(r.kind, r.summary)).append(',')
                .append(csvField(r.summary)).append(',')
                .append(r.size).append(',')
                .append(csvField(r.hex ?: ""))
                .append("\r\n")
        }
        return sb.toString()
    }

    /** Degrees with at most 7 decimals (the over-air resolution), no exponent, locale independent. */
    private fun deg(d: Double): String = BigDecimal.valueOf(d).setScale(7, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    private fun summary(s: SessionSnapshot): String {
        val parts = ArrayList<String>()
        parts += if (s.startedMs != null) {
            "TAKwave gateway session started ${isoTime(s.startedMs)}, exported ${isoTime(s.exportedMs)}."
        } else {
            "No gateway session has run since TAKwave started; exported ${isoTime(s.exportedMs)}."
        }
        if (s.stations.isEmpty()) {
            parts += "No stations heard."
        } else {
            parts += "Stations heard: ${s.stations.size}."
            val noPos = s.stations.filter { it.points.isEmpty() }
            if (noPos.isNotEmpty()) parts += "Heard without a position: ${noPos.joinToString(", ") { it.label }}."
        }
        parts += "Positions are as heard on the air, at most ${s.maxPointsPerStation} per station (older ones dropped first). " +
            "Relayed items are store-and-forward copies passed on by another station."
        return parts.joinToString(" ")
    }

    private fun count(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

    private fun trackDesc(t: StationTrack, own: Boolean): String {
        val base = if (own) {
            "This station's own track, ${count(t.points.size, "position")}"
        } else {
            "${count(t.packets, "packet")} heard, first ${isoTime(t.firstHeardMs)}, last ${isoTime(t.lastHeardMs)}; ${count(t.points.size, "position")}"
        }
        return base + if (t.droppedPoints > 0) " (${count(t.droppedPoints, "older position")} dropped)" else ""
    }

    private fun waypointName(w: Waypoint) = if (w.relayed) "${w.name} (relayed via ${w.from})" else "${w.name} (from ${w.from})"

    private fun waypointType(w: Waypoint): String {
        val kind = if (w.kind == WaypointKind.ALERT) "alert" else "marker"
        return if (w.relayed) "relayed $kind" else kind
    }

    private fun waypointDesc(w: Waypoint): String {
        val how = if (w.relayed) "store-and-forward copy relayed by ${w.from}" else "heard from ${w.from}"
        val age = if (w.ageS > 0) ", sent ${w.ageS} s before it was heard" else ""
        return "${if (w.kind == WaypointKind.ALERT) "Emergency alert" else "Marker"} $how at ${isoTime(w.timeMs)}$age"
    }

    /** GPX 1.1: a waypoint for each station's last position, markers and alerts, and one track per station. */
    fun gpx(s: SessionSnapshot): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"TAKwave\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("  <metadata>\n")
        sb.append("    <name>TAKwave session</name>\n")
        sb.append("    <desc>").append(xmlEscape(summary(s))).append("</desc>\n")
        sb.append("    <time>").append(isoTime(s.exportedMs)).append("</time>\n")
        sb.append("  </metadata>\n")

        fun wpt(lat: Double, lon: Double, timeMs: Long, name: String, desc: String, type: String) {
            sb.append("  <wpt lat=\"").append(deg(lat)).append("\" lon=\"").append(deg(lon)).append("\">\n")
            sb.append("    <time>").append(isoTime(timeMs)).append("</time>\n")
            sb.append("    <name>").append(xmlEscape(name)).append("</name>\n")
            sb.append("    <desc>").append(xmlEscape(desc)).append("</desc>\n")
            sb.append("    <type>").append(xmlEscape(type)).append("</type>\n")
            sb.append("  </wpt>\n")
        }

        val tracks = listOfNotNull(s.own?.let { it to true }) + s.stations.map { it to false }
        for ((t, own) in tracks) {
            val p = t.points.lastOrNull() ?: continue
            wpt(p.lat, p.lon, p.timeMs, t.label, "Last position. " + trackDesc(t, own), if (own) "own" else "heard")
        }
        for (w in s.waypoints) wpt(w.lat, w.lon, w.timeMs, waypointName(w), waypointDesc(w), waypointType(w))

        for ((t, own) in tracks) {
            if (t.points.isEmpty()) continue
            sb.append("  <trk>\n")
            sb.append("    <name>").append(xmlEscape(t.label)).append("</name>\n")
            sb.append("    <desc>").append(xmlEscape(trackDesc(t, own))).append("</desc>\n")
            sb.append("    <type>").append(if (own) "own" else "heard").append("</type>\n")
            sb.append("    <trkseg>\n")
            for (p in t.points) {
                sb.append("      <trkpt lat=\"").append(deg(p.lat)).append("\" lon=\"").append(deg(p.lon)).append("\">")
                    .append("<time>").append(isoTime(p.timeMs)).append("</time></trkpt>\n")
            }
            sb.append("    </trkseg>\n")
            sb.append("  </trk>\n")
        }
        sb.append("</gpx>\n")
        return sb.toString()
    }

    /**
     * KML 2.2 for ATAK and Google Earth: per station a placemark at its last position and a line
     * through its positions (with the time span), plus markers and alerts. Relayed copies use
     * their own style. Plain KML only (no gx: extensions, no icon URLs), so it opens offline.
     */
    fun kml(s: SessionSnapshot): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        sb.append("  <name>TAKwave session</name>\n")
        sb.append("  <description>").append(xmlEscape(summary(s))).append("</description>\n")
        // KML colors are aabbggrr.
        for ((id, color) in listOf("own" to "ffff8800", "heard" to "ff00cc00", "marker" to "ff00ccff", "alert" to "ff0000ff", "relayed" to "ffaaaaaa")) {
            sb.append("  <Style id=\"").append(id).append("\"><IconStyle><color>").append(color)
                .append("</color></IconStyle><LineStyle><color>").append(color).append("</color><width>3</width></LineStyle></Style>\n")
        }

        fun placemark(name: String, desc: String, style: String, timeMs: Long, lat: Double, lon: Double) {
            sb.append("    <Placemark>\n")
            sb.append("      <name>").append(xmlEscape(name)).append("</name>\n")
            sb.append("      <description>").append(xmlEscape(desc)).append("</description>\n")
            sb.append("      <TimeStamp><when>").append(isoTime(timeMs)).append("</when></TimeStamp>\n")
            sb.append("      <styleUrl>#").append(style).append("</styleUrl>\n")
            sb.append("      <Point><coordinates>").append(deg(lon)).append(',').append(deg(lat)).append(",0</coordinates></Point>\n")
            sb.append("    </Placemark>\n")
        }

        fun station(t: StationTrack, own: Boolean) {
            val last = t.points.lastOrNull() ?: return
            val style = if (own) "own" else "heard"
            placemark(t.label, trackDesc(t, own), style, last.timeMs, last.lat, last.lon)
            if (t.points.size < 2) return
            sb.append("    <Placemark>\n")
            sb.append("      <name>").append(xmlEscape("${t.label} track")).append("</name>\n")
            sb.append("      <TimeSpan><begin>").append(isoTime(t.points.first().timeMs)).append("</begin><end>")
                .append(isoTime(last.timeMs)).append("</end></TimeSpan>\n")
            sb.append("      <styleUrl>#").append(style).append("</styleUrl>\n")
            sb.append("      <LineString><tessellate>1</tessellate><coordinates>")
            sb.append(t.points.joinToString(" ") { "${deg(it.lon)},${deg(it.lat)},0" })
            sb.append("</coordinates></LineString>\n")
            sb.append("    </Placemark>\n")
        }

        val own = s.own
        if (own != null && own.points.isNotEmpty()) {
            sb.append("  <Folder>\n    <name>This station</name>\n")
            station(own, true)
            sb.append("  </Folder>\n")
        }
        if (s.stations.any { it.points.isNotEmpty() }) {
            sb.append("  <Folder>\n    <name>Stations heard</name>\n")
            for (t in s.stations) station(t, false)
            sb.append("  </Folder>\n")
        }
        if (s.waypoints.isNotEmpty()) {
            sb.append("  <Folder>\n    <name>Markers and alerts</name>\n")
            for (w in s.waypoints) {
                val style = when {
                    w.relayed -> "relayed"
                    w.kind == WaypointKind.ALERT -> "alert"
                    else -> "marker"
                }
                placemark(waypointName(w), waypointDesc(w), style, w.timeMs, w.lat, w.lon)
            }
            sb.append("  </Folder>\n")
        }
        sb.append("</Document>\n</kml>\n")
        return sb.toString()
    }
}
