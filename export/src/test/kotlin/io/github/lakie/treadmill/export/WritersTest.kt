package io.github.lakie.treadmill.export

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WritersTest {
    private val start = 1_798_356_605_000L // 2026-12-27T07:30:05Z

    private fun session(samples: List<ExportSample>, distance: Int = 30, avgHr: Int? = 130, maxHr: Int? = 140) = ExportSession(
        startedAtMillis = start, durationSeconds = 5, distanceMeters = distance, caloriesKcal = 2,
        avgHeartRateBpm = avgHr, maxHeartRateBpm = maxHr, samples = samples,
    )

    private val samples = listOf(
        ExportSample(0, 50, 0, 0, 0),
        ExportSample(1, 50, 2, 120, 1),
        ExportSample(2, 60, 2, 130, 3),
        ExportSample(3, 60, 2, 140, 5),
        ExportSample(5, 60, 2, 0, 9),
    )

    private fun validate(xml: String) {
        val schema = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
            .newSchema(StreamSource(javaClass.getResourceAsStream("/tcx-v2-subset.xsd")))
        schema.newValidator().validate(StreamSource(StringReader(xml)))
    }

    private fun parse(xml: String): Element {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        return f.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    }

    private fun Element.children(name: String): List<Element> {
        val out = ArrayList<Element>()
        var n = firstChild
        while (n != null) {
            if (n is Element && n.localName == name) out += n
            n = n.nextSibling
        }
        return out
    }

    private fun Element.child(name: String): Element? = children(name).singleOrNull()

    private fun Element.text(name: String): String? = child(name)?.textContent

    @Test
    fun tcxIsValidAgainstSchemaSubsetAndHasExpectedStructure() {
        val xml = TcxWriter.write(session(samples))
        validate(xml)
        val root = parse(xml)
        assertEquals(TcxWriter.NS_TCX, root.namespaceURI)
        val activity = root.child("Activities")!!.child("Activity")!!
        assertEquals("Running", activity.getAttribute("Sport"))
        assertEquals("2026-12-27T07:30:05Z", activity.text("Id"))
        val lap = activity.child("Lap")!!
        assertEquals("2026-12-27T07:30:05Z", lap.getAttribute("StartTime"))
        assertEquals("5", lap.text("TotalTimeSeconds"))
        assertEquals("30.0", lap.text("DistanceMeters"))
        assertEquals("1.667", lap.text("MaximumSpeed"))
        assertEquals("2", lap.text("Calories"))
        assertEquals("130", lap.child("AverageHeartRateBpm")!!.text("Value"))
        assertEquals("140", lap.child("MaximumHeartRateBpm")!!.text("Value"))
        val points = lap.child("Track")!!.children("Trackpoint")
        assertEquals(5, points.size)
        assertEquals(listOf("07:30:05", "07:30:06", "07:30:07", "07:30:08", "07:30:10"), points.map { it.text("Time")!!.substring(11, 19) })
        assertEquals(listOf("0.0", "1.0", "3.0", "5.0", "9.0"), points.map { it.text("DistanceMeters") })
        // Пульс 0 не пишеться (у схемі Value ≥ 1).
        assertEquals(listOf(null, "120", "130", "140", null), points.map { it.child("HeartRateBpm")?.text("Value") })
        // Без GPS.
        assertTrue(points.all { it.child("Position") == null })
        // Швидкість у TPX (м/с).
        val speed = points[2].child("Extensions")!!.getElementsByTagNameNS(TcxWriter.NS_EXT, "Speed").item(0).textContent
        assertEquals("1.667", speed)
        // Віртуальна висота: накопичений підйом, не спадає.
        val alt = points.map { it.text("AltitudeMeters")!!.toDouble() }
        assertEquals(0.0, alt.first())
        assertTrue(alt.zipWithNext().all { (a, b) -> b >= a })
        // Відрізок рахується за попереднім семплом: 1.389 м/с × 1 с × 2 % + 1.667 × 1 × 2 % + 1.667 × 2 × 2 % ≈ 0.128 м.
        assertEquals("0.1", points.last().text("AltitudeMeters"))
    }

    @Test
    fun tcxNotesGoAfterTheLapEscapedAndWithoutGps() {
        val note = "Віртуальний маршрут «Гори <&> \"A\"» на доріжці (без GPS)\u0001\n2 км"
        val xml = TcxWriter.write(session(samples).copy(notes = note))
        validate(xml)
        val activity = parse(xml).child("Activities")!!.child("Activity")!!
        assertEquals("Віртуальний маршрут «Гори <&> \"A\"» на доріжці (без GPS)\n2 км", activity.text("Notes"))
        val names = ArrayList<String>()
        var n = activity.firstChild
        while (n != null) {
            if (n is Element) names += n.localName
            n = n.nextSibling
        }
        assertEquals(listOf("Id", "Lap", "Notes"), names)
        assertTrue(activity.getElementsByTagNameNS(TcxWriter.NS_TCX, "Position").length == 0)
        // Без нотатки й з порожньою — без елемента; довга — обрізана.
        assertNull(parse(TcxWriter.write(session(samples))).child("Activities")!!.child("Activity")!!.child("Notes"))
        assertNull(parse(TcxWriter.write(session(samples).copy(notes = " \u0002 "))).child("Activities")!!.child("Activity")!!.child("Notes"))
        val long = TcxWriter.write(session(samples).copy(notes = "й".repeat(5_000)))
        validate(long)
        assertEquals(TcxWriter.MAX_NOTES, parse(long).child("Activities")!!.child("Activity")!!.text("Notes")!!.length)
    }

    @Test
    fun tcxWithoutSamplesOrHeartRateIsStillValid() {
        val xml = TcxWriter.write(session(emptyList(), avgHr = null, maxHr = null))
        validate(xml)
        val lap = parse(xml).child("Activities")!!.child("Activity")!!.child("Lap")!!
        assertNull(lap.child("Track"))
        assertNull(lap.child("AverageHeartRateBpm"))
        assertNull(lap.child("MaximumSpeed"))
    }

    @Test
    fun tcxClampsSchemaLimits() {
        val s = ExportSession(start, 60, 100, 70_000, 300, 300, listOf(ExportSample(0, 50, 0, 300, 0)))
        val xml = TcxWriter.write(s)
        validate(xml)
        assertTrue("<Calories>65535</Calories>" in xml)
        assertFalse("<Value>300</Value>" in xml)
    }

    @Test
    fun tcxWithoutVirtualAltitude() {
        val xml = TcxWriter.write(session(samples), TcxWriter.Options(virtualAltitude = false))
        validate(xml)
        assertFalse("AltitudeMeters" in xml)
    }

    @Test
    fun csvRfc4180AndLocaleFree() {
        val csv = CsvWriter.write(session(samples))
        val lines = csv.split("\r\n")
        assertEquals("elapsed_s,time_utc,speed_kmh,incline_percent,heart_rate_bpm,distance_m", lines[0])
        assertEquals("0,2026-12-27T07:30:05Z,5.0,0,,0.0", lines[1])
        assertEquals("2,2026-12-27T07:30:07Z,6.0,2,130,3.0", lines[3])
        assertEquals("5,2026-12-27T07:30:10Z,6.0,2,,9.0", lines[5])
        assertEquals("", lines.last()) // завершальний CRLF
        assertEquals(7, lines.size)
        assertTrue(lines.dropLast(1).all { it.count { c -> c == ',' } == 5 })
    }

    @Test
    fun legacyDistanceIsEstimatedAndScaledToTotal() {
        val legacy = samples.map { it.copy(distanceMeters = null) }
        val points = session(legacy, distance = 18).samplesWithDistance()
        assertEquals(0.0, points.first().distanceMeters)
        assertEquals(18.0, points.last().distanceMeters, 1e-9)
        assertTrue(points.zipWithNext().all { (a, b) -> b.distanceMeters >= a.distanceMeters })
    }

    @Test
    fun knownDistanceNeverDecreasesAndGapsCarryForward() {
        val s = session(listOf(ExportSample(0, 50, 0, 0, 5), ExportSample(1, 50, 0, 0, null), ExportSample(2, 50, 0, 0, 3), ExportSample(3, 50, 0, 0, 7)))
        assertEquals(listOf(5.0, 5.0, 5.0, 7.0), s.samplesWithDistance().map { it.distanceMeters })
    }

    @Test
    fun cleanSamplesSortsDropsDuplicatesAndNegatives() {
        val s = session(listOf(ExportSample(2, 50, 0, 0, 2), ExportSample(1, 50, -1, -5, 1), ExportSample(2, 99, 0, 0, 2), ExportSample(-1, 50, 0, 0, 0)))
        val c = s.cleanSamples()
        assertEquals(listOf(1, 2), c.map { it.elapsedSeconds })
        assertEquals(0, c[0].inclinePercent)
        assertEquals(0, c[0].heartRateBpm)
        assertEquals(50, c[1].speedTenthsKmh)
    }

    @Test
    fun fileNamesAreLocalTimeAndSafe() {
        val s = session(samples)
        assertEquals("treadmill-2026-12-27_0930.tcx", ExportFormat.fileName(s, 2 * 3_600_000, ExportFormat.TCX))
        assertEquals("treadmill-2026-12-27_0730.csv", ExportFormat.fileName(s, 0, ExportFormat.CSV))
        assertTrue(ExportFormat.isSafeFileName("treadmill-2026-12-27_0730-2.tcx"))
        for (bad in listOf("", "../x.tcx", "a/b.tcx", ".hidden", "a..b", "тренування.tcx", "x".repeat(129))) {
            assertFalse(ExportFormat.isSafeFileName(bad), bad)
        }
    }
}
