package io.github.lakie.treadmill.console.route

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackParserTest {
    private fun gpx(body: String, head: String = """<?xml version="1.0" encoding="UTF-8"?>""") =
        """$head<gpx version="1.1" creator="test" xmlns="http://www.topografix.com/GPX/1/1">$body</gpx>"""

    private fun ok(text: String, format: TrackFormat = TrackFormat.GPX): RawTrack =
        assertIs<TrackParseResult.Ok>(TrackParser.parse(text, format), text.take(200)).track

    private fun failed(text: String, format: TrackFormat = TrackFormat.GPX): String =
        assertIs<TrackParseResult.Failed>(TrackParser.parse(text, format)).reason

    @Test
    fun `GPX - trkpt with lat lon ele time, track name, several segments`() {
        val t = ok(
            gpx(
                """<metadata><time>2024-05-01T07:00:00Z</time></metadata>
                <trk><name>Говерла &amp; Петрос</name>
                  <trkseg>
                    <trkpt lat="48.1600" lon="24.5000"><ele>1250.5</ele><time>2024-05-01T07:12:33Z</time></trkpt>
                    <trkpt lat='48.1601' lon='24.5001'><ele>1251.0</ele><time>2024-05-01T07:12:34.500Z</time><extensions><hr>120</hr></extensions></trkpt>
                  </trkseg>
                  <trkseg><trkpt lat="48.1602" lon="24.5002"/></trkseg>
                </trk>""",
            ),
        )
        assertEquals(3, t.points.size)
        assertEquals("Говерла & Петрос", t.name)
        assertEquals(TrackPoint(48.16, 24.5, 1250.5, IsoTime.parseMillis("2024-05-01T07:12:33Z")), t.points[0])
        assertEquals(500, (t.points[1].timeMillis!! - t.points[0].timeMillis!!) - 1000)
        assertNull(t.points[2].elevationMeters)
        assertFalse(t.truncated)
        assertEquals(0, t.rejected)
    }

    @Test
    fun `GPX with prefixes, comments, CDATA and a DOCTYPE`() {
        val t = ok(
            """<?xml version="1.0"?><!DOCTYPE gpx><!-- коментар <trkpt lat="1" lon="1"> -->
            <g:gpx xmlns:g="http://www.topografix.com/GPX/1/1"><g:trk><g:trkseg>
            <g:trkpt lat="50.0" lon="30.0"><g:ele><![CDATA[100]]></g:ele></g:trkpt>
            <g:trkpt lat="50.001" lon="30.0"><g:ele> 101 </g:ele></g:trkpt>
            </g:trkseg></g:trk></g:gpx>""",
        )
        assertEquals(listOf(100.0, 101.0), t.points.map { it.elevationMeters })
    }

    @Test
    fun `external entities are never expanded (no XXE)`() {
        val t = ok(
            """<?xml version="1.0"?><!DOCTYPE gpx [<!ENTITY xxe SYSTEM "file:///etc/passwd"> <!ENTITY big "aaaa">]>
            <gpx><trk><name>&xxe;&big;</name><trkseg><trkpt lat="1" lon="1"/><trkpt lat="1.001" lon="1"/></trkseg></trk></gpx>""",
        )
        assertEquals("&xxe;&big;", t.name)
    }

    @Test
    fun `truncated file keeps the points before the cut`() {
        val full = gpx(
            (0 until 10).joinToString("") { """<trkpt lat="50.${1000 + it}" lon="30.0"><ele>${100 + it}</ele></trkpt>""" }.let { "<trk><trkseg>$it</trkseg></trk>" },
        )
        val cut = full.substring(0, full.indexOf("50.1007") + 3)
        val t = ok(cut)
        assertTrue(t.truncated)
        assertEquals(7, t.points.size)
    }

    @Test
    fun `broken values are rejected or cleaned, not fatal`() {
        val t = ok(
            gpx(
                """<trk><trkseg>
                <trkpt lat="91" lon="30"><ele>1</ele></trkpt>
                <trkpt lat="abc" lon="30"/>
                <trkpt lon="30"/>
                <trkpt lat="50" lon="30"><ele>NaN</ele><time>вчора</time></trkpt>
                <trkpt lat="50.001" lon="30"><ele>99999</ele><time>2024-02-30T00:00:00Z</time></trkpt>
                <trkpt lat="50.002" lon="30"><ele>5</ele></trkpt>
                </trkseg></trk>""",
            ),
        )
        assertEquals(3, t.points.size)
        assertEquals(listOf(null, null, 5.0), t.points.map { it.elevationMeters })
        assertEquals(listOf(null, null, null), t.points.map { it.timeMillis })
        assertEquals(5, t.rejected)
    }

    @Test
    fun `route points are used only when there is no track`() {
        val t = ok(gpx("""<rte><rtept lat="1" lon="1"/><rtept lat="1.01" lon="1"/></rte>"""))
        assertEquals(2, t.points.size)
        val both = ok(gpx("""<rte><rtept lat="1" lon="1"/><rtept lat="1.01" lon="1"/></rte><trk><trkseg><trkpt lat="2" lon="2"/><trkpt lat="2.01" lon="2"/><trkpt lat="2.02" lon="2"/></trkseg></trk>"""))
        assertEquals(3, both.points.size)
    }

    @Test
    fun `not a GPX, empty, one point, garbage`() {
        assertTrue(failed("").contains("не GPX"))
        assertTrue(failed("<html><body>404</body></html>").contains("не GPX"))
        assertTrue(failed(gpx("""<trk><trkseg><trkpt lat="1" lon="1"/></trkseg></trk>""")).contains("менше двох"))
        assertTrue(failed("""<gpx><trk><trkseg><trkpt lat="1" """).contains("обірвано"))
        assertTrue(failed("\u0000\u0001\u0002 binary <<<>>> &&&").isNotEmpty())
        assertTrue(failed("""<gpx><trk><trkseg><trkpt lat="1" lon="1"/></trkseg></trk></gpx>""", TrackFormat.TCX).contains("не TCX"))
    }

    @Test
    fun `random cuts and byte noise never throw`() {
        val base = gpx(
            (0 until 50).joinToString("") { """<trkpt lat="50.${1000 + it}" lon="30.0"><ele>${100 + it}</ele><time>2024-05-01T07:00:${10 + it % 40}Z</time></trkpt>""" }
                .let { "<trk><trkseg>$it</trkseg></trk>" },
        )
        val r = kotlin.random.Random(7)
        repeat(300) {
            val chars = base.toCharArray()
            repeat(r.nextInt(1, 20)) { chars[r.nextInt(chars.size)] = "<>&\"'/= x\u0000;".random(r) }
            val text = String(chars).substring(0, r.nextInt(1, chars.size + 1))
            TrackParser.parse(text, TrackFormat.GPX) // не кидає
            TrackParser.parse(text, TrackFormat.TCX)
        }
    }

    @Test
    fun `TCX with positions and TCX from an indoor watch without GPS`() {
        val tcx = """<?xml version="1.0"?><TrainingCenterDatabase xmlns="http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2"><Activities><Activity Sport="Running"><Lap>
            <Track>
              <Trackpoint><Time>2024-05-01T07:00:00Z</Time><Position><LatitudeDegrees>50.0</LatitudeDegrees><LongitudeDegrees>30.0</LongitudeDegrees></Position><AltitudeMeters>120</AltitudeMeters><DistanceMeters>0</DistanceMeters></Trackpoint>
              <Trackpoint><Time>2024-05-01T07:00:05Z</Time><Position><LatitudeDegrees>50.0001</LatitudeDegrees><LongitudeDegrees>30.0</LongitudeDegrees></Position><AltitudeMeters>121</AltitudeMeters></Trackpoint>
              <Trackpoint><Time>2024-05-01T07:00:06Z</Time></Trackpoint>
            </Track></Lap></Activity></Activities></TrainingCenterDatabase>"""
        val t = ok(tcx, TrackFormat.TCX)
        assertEquals(2, t.points.size)
        assertEquals(1, t.rejected)
        assertEquals(120.0, t.points[0].elevationMeters)

        val indoor = """<TrainingCenterDatabase><Activities><Activity><Lap><Track>
            <Trackpoint><Time>2024-05-01T07:00:00Z</Time><DistanceMeters>0.0</DistanceMeters><AltitudeMeters>10</AltitudeMeters></Trackpoint>
            <Trackpoint><Time>2024-05-01T07:01:00Z</Time><DistanceMeters>150.0</DistanceMeters><AltitudeMeters>12</AltitudeMeters></Trackpoint>
            </Track></Lap></Activity></Activities></TrainingCenterDatabase>"""
        val i = ok(indoor, TrackFormat.TCX)
        assertEquals(listOf(0.0, 150.0), i.points.map { it.distanceMeters })
        assertFalse(i.points[0].hasPosition)
    }

    @Test
    fun `format by extension`() {
        assertEquals(TrackFormat.GPX, TrackParser.formatOf("Говерла.GPX"))
        assertEquals(TrackFormat.TCX, TrackParser.formatOf("a.b.tcx"))
        assertNull(TrackParser.formatOf("ride.fit"))
        assertNull(TrackParser.formatOf("gpx"))
    }

    @Test
    fun `ISO time - zones, fractions, invalid dates`() {
        val base = IsoTime.parseMillis("2024-05-01T07:12:33Z")!!
        assertEquals(1_714_547_553_000L, base)
        assertEquals(base, IsoTime.parseMillis("2024-05-01T10:12:33+03:00"))
        assertEquals(base, IsoTime.parseMillis("2024-05-01T10:12:33+0300"))
        assertEquals(base, IsoTime.parseMillis("2024-05-01T02:12:33-05"))
        assertEquals(base, IsoTime.parseMillis("2024-05-01T07:12:33"))
        assertEquals(base + 123, IsoTime.parseMillis("2024-05-01T07:12:33.123456Z"))
        assertEquals(base + 500, IsoTime.parseMillis("2024-05-01T07:12:33,5Z"))
        assertEquals(0L, IsoTime.parseMillis("1970-01-01T00:00:00Z"))
        assertEquals(951_782_400_000L, IsoTime.parseMillis("2000-02-29T00:00:00Z"))
        for (bad in listOf("", "2024-02-30T00:00:00Z", "2023-02-29T00:00:00Z", "2024-13-01T00:00:00Z", "2024-05-01T24:00:00Z", "2024-05-01", "yesterday", "2024-05-01T07:12:33+15:00")) {
            assertNull(IsoTime.parseMillis(bad), bad)
        }
    }
}
