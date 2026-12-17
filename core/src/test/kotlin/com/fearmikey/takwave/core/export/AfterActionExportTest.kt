// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.export

import com.fearmikey.takwave.core.codec.ChatMessage
import com.fearmikey.takwave.core.codec.EmergencyKind
import com.fearmikey.takwave.core.codec.EmergencyMessage
import com.fearmikey.takwave.core.codec.MarkerMessage
import com.fearmikey.takwave.core.codec.PliMessage
import com.fearmikey.takwave.core.codec.ReceiptKind
import com.fearmikey.takwave.core.codec.ReceiptMessage
import com.fearmikey.takwave.core.gateway.RfOutcome
import com.fearmikey.takwave.core.gateway.RxKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

class AfterActionExportTest {
    private val t0 = 1_800_000_000_000L // 2027-01-15T08:00:00Z

    private fun pli(call: String, lat: Double, lon: Double, uid: String = "uid-$call") =
        PliMessage(uid, call, "a-f-G-U-C", (lat * 1e7).toInt(), (lon * 1e7).toInt())

    private fun delivered(src: String, m: com.fearmikey.takwave.core.codec.TakMessage, relayed: Boolean = false, ageS: Int = 0) =
        RfOutcome("<event/>", m, src, relayed = relayed, ageS = ageS)

    private fun parse(xml: String): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        return f.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
    }

    private fun texts(doc: Document, tag: String): List<String> {
        val nodes = doc.getElementsByTagNameNS("*", tag)
        return (0 until nodes.length).map { nodes.item(it).textContent }
    }

    // ---- escaping and time ----

    @Test
    fun xmlEscapeHandlesMarkupQuotesAndControlCharacters() {
        assertEquals("A&amp;B &lt;x&gt; &quot;q&quot; &apos;s&apos;", AfterActionFormat.xmlEscape("A&B <x> \"q\" 's'"))
        // Characters XML 1.0 cannot carry at all are replaced, never passed through.
        assertEquals("a\uFFFDb\tc", AfterActionFormat.xmlEscape("a\u0001b\tc"))
        assertEquals("\uFFFD", AfterActionFormat.xmlEscape("\uD800"))
        assertEquals("\uD83D\uDE00", AfterActionFormat.xmlEscape("\uD83D\uDE00"))
    }

    @Test
    fun timesAreUtcIsoSeconds() {
        assertEquals("1970-01-01T00:00:00Z", AfterActionFormat.isoTime(0))
        assertEquals("2027-01-15T08:00:00Z", AfterActionFormat.isoTime(t0 + 999))
    }

    @Test
    fun csvFieldsQuoteCommasQuotesAndNewlines() {
        assertEquals("plain", AfterActionFormat.csvField("plain"))
        assertEquals("\"a,b\"", AfterActionFormat.csvField("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", AfterActionFormat.csvField("say \"hi\""))
        assertEquals("\"line1\nline2\"", AfterActionFormat.csvField("line1\nline2"))
        assertEquals("\"x\ry\"", AfterActionFormat.csvField("x\ry"))
        // Text that a spreadsheet would run as a formula is defused.
        assertEquals("'=HYPERLINK(1)", AfterActionFormat.csvField("=HYPERLINK(1)"))
        assertEquals("\"'+1,2\"", AfterActionFormat.csvField("+1,2"))
        assertEquals("'@x", AfterActionFormat.csvField("@x"))
    }

    // ---- packet log CSV ----

    @Test
    fun packetLogCsvHasHeaderCrlfAndMarksCopies() {
        val csv = AfterActionFormat.packetLogCsv(
            listOf(
                LogRecord(t0, "RX", "N0AAA-1: chat \"hi, all\" [relayed] [sent 30 s ago]", 42, "C0 00"),
                LogRecord(t0 + 1000, "TX", "[relay] chat from N0BBB", 40, "C0 01"),
                LogRecord(t0 + 2000, "TX", "[resend] marker Rally", 38, null),
                LogRecord(t0 + 3000, "INFO", "Gateway started\non 8087", 0, null),
                LogRecord(t0 + 4000, "RX", "N0CCC-7: position N0CCC", 30, "AB"),
            ),
        )
        val lines = csv.split("\r\n")
        assertEquals(AfterActionFormat.CSV_HEADER, lines[0])
        assertEquals("2027-01-15T08:00:00Z,RX,N0AAA-1,relayed,\"N0AAA-1: chat \"\"hi, all\"\" [relayed] [sent 30 s ago]\",42,C0 00", lines[1])
        assertEquals("2027-01-15T08:00:01Z,TX,,relay,[relay] chat from N0BBB,40,C0 01", lines[2])
        assertEquals("2027-01-15T08:00:02Z,TX,,resend,[resend] marker Rally,38,", lines[3])
        assertEquals("2027-01-15T08:00:03Z,INFO,,,\"Gateway started\non 8087\",0,", lines[4])
        assertEquals("2027-01-15T08:00:04Z,RX,N0CCC-7,,N0CCC-7: position N0CCC,30,AB", lines[5])
        assertTrue(csv.endsWith("\r\n"))
    }

    @Test
    fun emptyPacketLogCsvIsJustTheHeader() {
        assertEquals(AfterActionFormat.CSV_HEADER + "\r\n", AfterActionFormat.packetLogCsv(emptyList()))
    }

    // ---- recorder ----

    @Test
    fun recorderBuildsTimestampedTracksFromDirectPositionReports() {
        val r = SessionRecorder()
        r.reset(t0, "N0OWN")
        r.onRfOutcome(delivered("N0AAA-1", pli("ALPHA", 30.0, -97.0)), t0 + 1000)
        r.onRfOutcome(delivered("N0AAA-1", pli("ALPHA", 30.001, -97.001)), t0 + 61_000)
        // A repeat of something already received counts as heard but adds no point.
        r.onRfOutcome(RfOutcome(null, pli("ALPHA", 30.001, -97.001), "N0AAA-1", note = "already received", kind = RxKind.REPEAT), t0 + 62_000)
        // A chat names the station but has no position.
        r.onRfOutcome(delivered("N0BBB", ChatMessage("m1", "u-b", "BRAVO", "All Chat Rooms", "All Chat Rooms", "hi")), t0 + 70_000)
        // Not TAKwave traffic is ignored.
        r.onRfOutcome(RfOutcome(null, source = "APRS-1", note = "not a TAKwave frame", kind = RxKind.OTHER), t0 + 80_000)
        val s = r.snapshot(t0 + 90_000)
        assertEquals(t0, s.startedMs)
        assertEquals(listOf("N0BBB", "N0AAA-1"), s.stations.map { it.station })
        val a = s.stations.first { it.station == "N0AAA-1" }
        assertEquals("ALPHA", a.takCallsign)
        assertEquals(3, a.packets)
        assertEquals(listOf(t0 + 1000, t0 + 61_000), a.points.map { it.timeMs })
        assertEquals(30.001, a.points.last().lat, 1e-6)
        val b = s.stations.first { it.station == "N0BBB" }
        assertEquals("BRAVO", b.takCallsign)
        assertTrue(b.points.isEmpty())
        assertNull(s.own)
    }

    @Test
    fun alertReceiptNamesAndPlacesTheStationThatHeardTheAlert() {
        val r = SessionRecorder()
        r.reset(t0, "N0OWN")
        val receipt = ReceiptMessage(ReceiptKind.ALERT_HEARD, listOf(0x1234), "CHARLIE", (30.5 * 1e7).toInt(), (-97.5 * 1e7).toInt())
        r.onRfOutcome(RfOutcome(null, receipt, "N0CCC", kind = RxKind.DELIVERED), t0 + 5_000)
        // A chat receipt carries no name or position.
        r.onRfOutcome(RfOutcome(null, ReceiptMessage(ReceiptKind.CHAT_DELIVERED, listOf(1)), "N0DDD", kind = RxKind.DELIVERED), t0 + 6_000)
        val s = r.snapshot(t0 + 10_000)
        val c = s.stations.first { it.station == "N0CCC" }
        assertEquals("CHARLIE", c.takCallsign)
        assertEquals(listOf(t0 + 5_000), c.points.map { it.timeMs })
        assertEquals(-97.5, c.points.single().lon, 1e-6)
        val d = s.stations.first { it.station == "N0DDD" }
        assertNull(d.takCallsign)
        assertTrue(d.points.isEmpty())
    }

    @Test
    fun trackPointsAreCappedPerStationKeepingTheNewest() {
        val r = SessionRecorder(maxPointsPerStation = 3)
        r.reset(t0, null)
        for (i in 0 until 5) r.onRfOutcome(delivered("N0AAA", pli("A", 30.0 + i * 0.01, -97.0)), t0 + i * 1000L)
        val a = r.snapshot(t0 + 10_000).stations.single()
        assertEquals(listOf(t0 + 2000, t0 + 3000, t0 + 4000), a.points.map { it.timeMs })
        assertEquals(2, a.droppedPoints)
        assertEquals(5, a.packets)
    }

    @Test
    fun stationCountIsCappedDroppingTheLeastRecentlyHeard() {
        val r = SessionRecorder(maxStations = 2)
        r.reset(t0, null)
        r.onRfOutcome(delivered("N0AAA", pli("A", 30.0, -97.0)), t0 + 1)
        r.onRfOutcome(delivered("N0BBB", pli("B", 30.0, -97.0)), t0 + 2)
        r.onRfOutcome(delivered("N0AAA", pli("A", 30.1, -97.0)), t0 + 3)
        r.onRfOutcome(delivered("N0CCC", pli("C", 30.0, -97.0)), t0 + 4)
        assertEquals(setOf("N0AAA", "N0CCC"), r.snapshot(t0 + 5).stations.map { it.station }.toSet())
    }

    @Test
    fun relayedAndDirectMarkersAndAlertsBecomeWaypointsMarkedByHowTheyArrived() {
        val r = SessionRecorder()
        r.reset(t0, null)
        val marker = MarkerMessage("mk1", "a-u-G", "Rally <1>", 301_000_000, -970_000_000)
        r.onRfOutcome(delivered("N0AAA", marker), t0 + 1000)
        // A newer copy of the same marker replaces the older waypoint.
        r.onRfOutcome(delivered("N0BBB", marker.copy(latE7 = 302_000_000), relayed = true, ageS = 90), t0 + 2000)
        val alert = EmergencyMessage("u9-9-1-1", "u9", EmergencyKind.ALERT_911, "ZULU-Alert", "ZULU", 303_000_000, -971_000_000)
        r.onRfOutcome(delivered("N0BBB", alert, relayed = true, ageS = 30), t0 + 3000)
        // A relayed alert describes its author, not the relay: no track point for the relay.
        val s = r.snapshot(t0 + 4000)
        assertTrue(s.stations.first { it.station == "N0BBB" }.points.isEmpty())
        assertEquals(2, s.waypoints.size)
        val m = s.waypoints.first { it.kind == WaypointKind.MARKER }
        assertEquals("Rally <1>", m.name)
        assertTrue(m.relayed)
        assertEquals("N0BBB", m.from)
        assertEquals(90, m.ageS)
        assertEquals(30.2, m.lat, 1e-6)
        val al = s.waypoints.first { it.kind == WaypointKind.ALERT }
        assertTrue(al.relayed)
        assertEquals("911 Alert: ZULU", al.name)
        // A direct alert with a position also moves the author's own track.
        r.onRfOutcome(delivered("N0ZZZ", alert), t0 + 5000)
        assertEquals(1, r.snapshot(t0 + 6000).stations.first { it.station == "N0ZZZ" }.points.size)
    }

    @Test
    fun ownPositionIsRecordedWhenItMovesOrEveryFewMinutes() {
        val r = SessionRecorder()
        r.reset(t0, "N0OWN")
        r.onOwnPosition(30.0, -97.0, t0)
        r.onOwnPosition(30.0, -97.0, t0 + 1000) // same place, too soon
        r.onOwnPosition(30.0005, -97.0, t0 + 2000) // moved
        r.onOwnPosition(30.0005, -97.0, t0 + 2000 + SessionRecorder.OWN_STILL_INTERVAL_MS) // still, but due
        r.onOwnPosition(Double.NaN, -97.0, t0 + 900_000) // never recorded
        r.onOwnPosition(91.0, -97.0, t0 + 900_000) // never recorded
        val own = r.snapshot(t0 + 1_000_000).own!!
        assertEquals("N0OWN", own.station)
        assertEquals(3, own.points.size)
    }

    @Test
    fun resetStartsAFreshSession() {
        val r = SessionRecorder()
        r.reset(t0, null)
        r.onRfOutcome(delivered("N0AAA", pli("A", 30.0, -97.0)), t0 + 1)
        r.reset(t0 + 100, "N0OWN")
        val s = r.snapshot(t0 + 200)
        assertTrue(s.stations.isEmpty())
        assertEquals(t0 + 100, s.startedMs)
        assertTrue(SessionRecorder().snapshot(t0).stations.isEmpty())
        assertNull(SessionRecorder().snapshot(t0).startedMs)
    }

    // ---- GPX / KML ----

    private fun sampleSession(): SessionSnapshot {
        val r = SessionRecorder()
        r.reset(t0, "N0OWN")
        r.onOwnPosition(30.5, -97.5, t0 + 10)
        r.onRfOutcome(delivered("N0AAA-1", pli("A&B <\"x\">", 30.0, -97.0)), t0 + 1000)
        r.onRfOutcome(delivered("N0AAA-1", pli("A&B <\"x\">", 30.0012345, -97.0012345)), t0 + 61_000)
        r.onRfOutcome(delivered("N0BBB", ChatMessage("m1", "u-b", "B'RAVO", "r", "r", "hi")), t0 + 70_000)
        r.onRfOutcome(delivered("N0CCC", MarkerMessage("mk", "a-u-G", "LZ, \"north\"", 301_000_000, -970_000_000), relayed = true), t0 + 80_000)
        return r.snapshot(t0 + 100_000)
    }

    @Test
    fun gpxIsWellFormedAndCarriesTimestampedTracksPerStation() {
        val gpx = AfterActionFormat.gpx(sampleSession())
        val doc = parse(gpx)
        assertEquals("http://www.topografix.com/GPX/1/1", doc.documentElement.namespaceURI)
        assertEquals("1.1", doc.documentElement.getAttribute("version"))
        val trkNames = texts(doc, "trk").size
        assertEquals(2, trkNames) // own + N0AAA-1; N0BBB has no position
        val names = texts(doc, "name")
        assertTrue(names.toString(), names.contains("N0AAA-1 (A&B <\"x\">)"))
        assertTrue(names.toString(), names.any { it.startsWith("LZ, \"north\"") && it.contains("relayed via N0CCC") })
        val pts = doc.getElementsByTagNameNS("*", "trkpt")
        val last = pts.item(pts.length - 1) as Element
        assertEquals("30.0012345", last.getAttribute("lat"))
        assertEquals("-97.0012345", last.getAttribute("lon"))
        assertEquals("2027-01-15T08:01:01Z", last.getElementsByTagNameNS("*", "time").item(0).textContent)
        // Stations heard without a position are still named.
        assertTrue(texts(doc, "desc").any { it.contains("N0BBB (B'RAVO)") })
        val types = texts(doc, "type")
        assertTrue(types.containsAll(listOf("own", "heard", "relayed marker")))
    }

    @Test
    fun kmlIsWellFormedWithLonLatCoordinatesAndRelayedStyle() {
        val kml = AfterActionFormat.kml(sampleSession())
        val doc = parse(kml)
        assertEquals("http://www.opengis.net/kml/2.2", doc.documentElement.namespaceURI)
        val coords = texts(doc, "coordinates")
        assertTrue(coords.toString(), coords.any { it.trim() == "-97.0012345,30.0012345,0" })
        assertTrue(coords.toString(), coords.any { it.trim().split(Regex("\\s+")).size == 2 }) // the track line
        val names = texts(doc, "name")
        assertTrue(names.contains("N0AAA-1 (A&B <\"x\">)"))
        assertTrue(texts(doc, "styleUrl").contains("#relayed"))
        assertTrue(texts(doc, "when").contains("2027-01-15T08:01:01Z"))
    }

    @Test
    fun emptySessionStillExportsValidFiles() {
        val empty = SessionRecorder().snapshot(t0)
        val gpx = parse(AfterActionFormat.gpx(empty))
        assertEquals(0, gpx.getElementsByTagNameNS("*", "trk").length)
        assertTrue(texts(gpx, "desc").single().contains("No stations heard"))
        val kml = parse(AfterActionFormat.kml(empty))
        assertEquals(0, kml.getElementsByTagNameNS("*", "Placemark").length)
        assertFalse(texts(kml, "description").isEmpty())
    }
}
