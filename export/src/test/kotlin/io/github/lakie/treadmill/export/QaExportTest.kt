package io.github.lakie.treadmill.export

import org.junit.jupiter.api.Disabled
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 5: TCX і CSV на крайніх даних, локаль і пояси, імена файлів «Поділитися»,
 * запити провайдера історії. Тести з `@Disabled("BUG-…")` падають на 506b2cf; опис — у звіті.
 */
class QaExportTest {
    private val start = 1_798_000_000_000L // 2026-12-…

    private fun session(samples: List<ExportSample>, distance: Int = 0, duration: Int = samples.lastOrNull()?.elapsedSeconds ?: 0, kcal: Int = 0, avg: Int? = null, max: Int? = null) =
        ExportSession(start, duration, distance, kcal, avg, max, samples)

    private fun validate(xml: String) {
        SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
            .newSchema(StreamSource(javaClass.getResourceAsStream("/tcx-v2-subset.xsd")))
            .newValidator().validate(StreamSource(StringReader(xml)))
    }

    private fun parse(xml: String): Element = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement

    private fun Element.all(tag: String) = getElementsByTagNameNS("*", tag).let { l -> (0 until l.length).map { l.item(it).textContent } }

    @Test
    fun `zero samples - a valid TCX without a track and a CSV with only the header`() {
        val s = session(emptyList(), distance = 0, duration = 0)
        val tcx = TcxWriter.write(s)
        validate(tcx)
        val root = parse(tcx)
        assertEquals(emptyList(), root.all("Trackpoint"))
        assertEquals(emptyList(), root.all("MaximumSpeed"))
        assertEquals("0.000", root.all("AvgSpeed").single())
        assertEquals(CsvWriter.HEADER.joinToString(",") + "\r\n", CsvWriter.write(s))
    }

    @Test
    fun `no heart rate at all and absurd values - no HeartRateBpm elements, caps for HR and calories, still valid`() {
        val samples = (0..120).map { ExportSample(it, 60, 2, if (it == 60) 300 else 0, it * 2) }
        val tcx = TcxWriter.write(session(samples, distance = 240, kcal = 70_000, avg = 0, max = 0))
        validate(tcx)
        val root = parse(tcx)
        assertEquals(listOf("255"), root.all("HeartRateBpm").map { it.trim() })
        assertEquals("65535", root.all("Calories").single())
        assertTrue(root.all("AverageHeartRateBpm").isEmpty() && root.all("MaximumHeartRateBpm").isEmpty())
        val csv = CsvWriter.write(session(samples, distance = 240)).split("\r\n").drop(1).filter { it.isNotEmpty() }
        assertEquals(121, csv.size)
        assertTrue(csv.all { it.split(',').size == 6 })
        assertEquals("", csv[0].split(',')[4], "пульс 0 — порожнє поле")
    }

    @Test
    fun `gaps in the samples keep the real time, distance never decreases, unsorted and duplicate seconds are cleaned`() {
        val samples = listOf(
            ExportSample(0, 50, 0, 0, 0), ExportSample(5, 50, 0, 0, null), ExportSample(1, 50, 0, 0, 1),
            ExportSample(300, 60, 0, 0, 400), ExportSample(300, 99, 0, 0, 1), ExportSample(301, 60, 0, 0, 2), ExportSample(-4, 1, 1, 1, 1),
        )
        val root = parse(TcxWriter.write(session(samples, distance = 402, duration = 301)))
        val times = root.all("Time").map { Instant.parse(it).toEpochMilli() }
        assertEquals(listOf(0L, 1, 5, 300, 301).map { start + it * 1000 }, times)
        val dist = root.all("DistanceMeters").drop(1).map { it.toDouble() } // перше — коло
        assertEquals(dist.sorted(), dist, "дистанція не спадає: $dist")
    }

    /**
     * BUG-25 (minor, довгі сесії): лічильники доріжки — один байт хвилин (b11, ≤ 255 хв) і
     * b13·100 + b14 метрів (≤ 25 599 м). Після переповнення (чи скидання) секунди семплів
     * повторюються: `cleanSamples` сортує за секундою й викидає «повтори», `workout_sample` має
     * первинний ключ `(workout_id, second)` і `INSERT OR IGNORE`. Друга частина довгого
     * тренування на столі-доріжці (> 4 год 15 хв) зникає з експорту, а точки змішуються.
     * Чи переповнюється b11 на справжній доріжці — не перевірено (у протоколі b10/b6 — кандидати
     * на години); навіть тоді підсумок і семпли мають рахувати від ведучого лічильника сесії.
     */
    @Disabled("BUG-25: секунди семплів після переповнення лічильника доріжки зникають з експорту")
    @Test
    fun `BUG-25 a session longer than the treadmill counter keeps every recorded second in order`() {
        val first = (0 until 15_360).map { ExportSample(it, 40, 0, 0, it) }
        val wrapped = (0 until 1_800).map { ExportSample(it, 40, 0, 0, 15_360 + it) } // 256 хв → 0
        val s = session(first + wrapped, distance = 17_160, duration = 17_160)
        val times = parse(TcxWriter.write(s)).all("Time")
        assertEquals(17_160, times.size)
        assertEquals(times.sorted(), times)
    }

    @Test
    fun `a six hour session is written quickly and the CSV has one row per second`() {
        val samples = (0..21_600).map { ExportSample(it, 45, 1, 100 + it % 50, it * 125 / 100) }
        val t0 = System.nanoTime()
        val csv = CsvWriter.write(session(samples, distance = 27_000))
        val tcx = TcxWriter.write(session(samples, distance = 27_000))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 10_000)
        assertEquals(21_602, csv.split("\r\n").count { it.isNotEmpty() })
        assertTrue(tcx.endsWith("</TrainingCenterDatabase>\n"))
    }

    @Test
    fun `files are byte-identical under any locale and default time zone`() {
        val samples = (0..90).map { ExportSample(it, 57, 3, 120, it * 158 / 100) }
        val s = session(samples, distance = 143, kcal = 12, avg = 120, max = 130)
        val loc = Locale.getDefault()
        val tz = TimeZone.getDefault()
        val reference = TcxWriter.write(s) + CsvWriter.write(s)
        try {
            for ((l, z) in listOf(Locale.forLanguageTag("uk-UA") to "Europe/Kyiv", Locale.forLanguageTag("ar-EG") to "Asia/Kathmandu", Locale.forLanguageTag("hi-IN-u-nu-deva") to "Pacific/Chatham", Locale.forLanguageTag("de-DE") to "America/St_Johns")) {
                Locale.setDefault(l)
                TimeZone.setDefault(TimeZone.getTimeZone(z))
                assertEquals(reference, TcxWriter.write(s) + CsvWriter.write(s), "$l / $z")
            }
        } finally {
            Locale.setDefault(loc)
            TimeZone.setDefault(tz)
        }
        assertFalse(reference.contains("57,") && reference.contains("5,7"))
    }

    @Test
    fun `file names use the local wall time of the start in odd offsets and across DST changes`() {
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmm")
        val moments = listOf(
            Instant.parse("2026-03-29T00:59:59Z"), Instant.parse("2026-03-29T01:00:00Z"), // Київ: перехід на літній
            Instant.parse("2026-10-25T00:30:00Z"), Instant.parse("2026-12-31T23:59:59Z"), Instant.parse("2028-02-29T12:00:00Z"),
        )
        for (zone in listOf("Europe/Kyiv", "Asia/Kathmandu", "Pacific/Marquesas", "Pacific/Kiritimati", "America/St_Johns", "UTC")) {
            val tz = TimeZone.getTimeZone(zone)
            for (m in moments) {
                val s = ExportSession(m.toEpochMilli(), 0, 0, 0, null, null, emptyList())
                val name = ExportFormat.fileName(s, tz.getOffset(m.toEpochMilli()), ExportFormat.TCX)
                assertEquals("treadmill-" + fmt.format(m.atZone(ZoneId.of(zone))) + ".tcx", name, "$zone $m")
                assertTrue(ExportFormat.isSafeFileName(name))
            }
        }
    }

    // ------------------------------------------------------------------ «Поділитися»: імена

    @Test
    fun `share file names reject traversal, separators, encodings, hidden and lookalike characters`() {
        val bad = listOf(
            "", ".", "..", "../console.db", "..%2Fconsole.db", "%2e%2e", "a/b.tcx", "a\\b.tcx", "/etc/passwd", ".hidden.tcx",
            "a..b.tcx", "x.tcx\u0000.png", "x\n.tcx", "ｔｒｅａｄ.tcx", "tre\u0430d.tcx", "a b.tcx", "a:b.tcx", "~.tcx", "x".repeat(129),
            "databases/console.db", "file:///x.tcx", "x.tcx?x=1", "x.tcx#a",
        )
        val accepted = bad.filter { ExportFormat.isSafeFileName(it) }
        assertEquals(emptyList(), accepted)
        assertTrue(ExportFormat.isSafeFileName("treadmill-2026-12-27_0930-2.tcx"))
    }

    // ------------------------------------------------------------------ Запити провайдера

    @Test
    fun `provider queries refuse every injection shape we could think of`() {
        val t = HistoryQueries.WORKOUTS
        val badSelections = listOf(
            "_id = ? OR 1=1", "_id = ?; DROP TABLE workout", "_id = (SELECT 1)", "_id = ? --", "_id = ? /* */", "_id IN (?)",
            "_id LIKE ?", "\"_id\" = ?", "_id = '1'", "_id = 1", "samples = ?", "zones = ?", "id = ?", "_id = ? AND", "AND _id = ?",
            "_id = ? AND AND profile_id = ?", "_id = ? ANDprofile_id = ?", "_id = ?\u0000", "_id = ? and(profile_id = ?)",
            "_id = ? UNION SELECT name FROM profile", "_id IS ?", "_id IS NOT ?", "_id = ? COLLATE NOCASE", "_id ＝ ?",
            "_id = ?1", "_id = :a", "_id = @a", "_id = \$a", "_id = ? AND profile_id = ? AND", "pin = ?", "weight_kg = ?",
        )
        for (sel in badSelections) {
            val n = sel.count { it == '?' }
            val r = runCatching { HistoryQueries.build(t, null, sel, Array(n) { "1" }, null) }
            assertTrue(r.isFailure, "прийнято selection «$sel»: ${r.getOrNull()}")
        }
        val badSorts = listOf("_id DESC; DROP TABLE workout", "(SELECT 1)", "_id DESC LIMIT 1", "random()", "1", "_id ASC, ", "samples", "_id DESC NULLS LAST", "_id COLLATE NOCASE")
        for (so in badSorts) assertTrue(runCatching { HistoryQueries.build(t, null, null, null, so) }.isFailure, "прийнято sortOrder «$so»")
        val badProjections = listOf(arrayOf("*"), arrayOf("samples"), arrayOf("_id, samples"), arrayOf("count(*)"), arrayOf("id"), arrayOf("_id AS x"), arrayOf("pin"))
        for (pr in badProjections) assertTrue(runCatching { HistoryQueries.build(t, pr, null, null, null) }.isFailure, "прийнято projection ${pr.toList()}")
        for (lim in listOf("0", "-1", "100001", "1 OFFSET 5", "1;", "1e3", "٣", "")) {
            assertTrue(runCatching { HistoryQueries.build(t, null, null, null, null, lim) }.isFailure, "прийнято limit «$lim»")
        }
        assertTrue(runCatching { HistoryQueries.build(HistoryQueries.PROFILES, arrayOf("pin"), null, null, null) }.isFailure)
        assertTrue(runCatching { HistoryQueries.build(HistoryQueries.PROFILES, null, "max_hr = ?", arrayOf("1"), null) }.isFailure)
    }

    @Test
    fun `hostile argument values stay values and the URI id cannot be widened by the selection`() {
        val q = HistoryQueries.build(
            HistoryQueries.SAMPLES, null, "second >= ? AND workout_id = ?", arrayOf("0", "2 OR 1=1"), "second DESC", "10", mapOf("workout_id" to 1L),
        )
        assertEquals(listOf("1", "0", "2 OR 1=1"), q.args)
        assertTrue(q.sql.contains("workout_id = ? AND (second >= ? AND workout_id = ?)"), q.sql)
        assertFalse(q.sql.contains(" OR "))
        assertTrue(q.sql.endsWith(" LIMIT 10"))
    }
}
