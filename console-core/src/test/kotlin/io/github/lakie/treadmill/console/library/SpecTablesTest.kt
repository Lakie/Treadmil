package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.SegmentLength
import io.github.lakie.treadmill.console.ProfileLimits
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Посегментна звірка каталогу з таблицями специфікації (`docs/programs/workout-library-spec.md`):
 * кожен рядок «ID | … | формула | загальний час» розбирається прямо з markdown і порівнюється з
 * розгорнутими сегментами каталогу (швидкість, секунди, нахил) — незалежно від DSL каталогу.
 * Таблиці базових тренувань (розділ 5) і таблиці планів, де є формула й тривалість (47 рядків).
 */
class SpecTablesTest {
    private data class Row(val id: String, val formula: String, val totalSeconds: Int, val line: Int)

    /** (швидкість: E…T або FIX:км/год·1000, секунди, нахил). */
    private data class Seg(val speed: String, val seconds: Int, val incline: Int)

    private val idRe = Regex("[a-z][a-z0-9_]+")

    private fun rows(): List<Row> {
        val spec = File("../docs/programs/workout-library-spec.md")
        assertTrue(spec.isFile, "немає ${spec.absolutePath}")
        val out = ArrayList<Row>()
        spec.readLines().forEachIndexed { n, l ->
            if (!l.startsWith("|")) return@forEachIndexed
            val c = l.trim().trim('|').split('|').map { it.trim() }
            val base = Regex("(\\d+):(\\d\\d)")
            val plan = Regex("(\\d+) хв")
            when {
                c.size >= 5 && idRe.matches(c[0]) && base.containsMatchIn(c[4]) -> {
                    val m = base.find(c[4])!!
                    out += Row(c[0], c[3], m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt(), n + 1)
                }
                c.size >= 4 && idRe.matches(c[1]) && plan.containsMatchIn(c[3]) ->
                    out += Row(c[1], c[2], plan.find(c[3])!!.groupValues[1].toInt() * 60, n + 1)
            }
        }
        return out
    }

    private fun seg(t: String): Seg {
        val m = Regex("([A-Z]+)\\((\\d+)(?:,([\\d.]+))?(?:,(\\d+))?\\)").matchEntire(t) ?: error("формула: $t")
        val (k, sec, a, b) = m.destructured
        return if (k == "FIX") {
            Seg("FIX:" + Math.round(a.toDouble() * 1000), sec.toInt(), b.toInt())
        } else {
            Seg(k, sec.toInt(), a.ifEmpty { "0" }.toInt())
        }
    }

    /** Формула → розгорнуті сегменти; «X або Y, вибір до старту» — перший варіант (за замовчуванням). */
    private fun expand(formula: String): List<Seg> {
        val f = formula.substringBefore(" або ").replace(", вибір до старту", "")
        val out = ArrayList<Seg>()
        for (p in Regex("\\[[^\\]]*\\]×\\d+|[A-Z]+\\([^)]*\\)").findAll(f).map { it.value }) {
            if (p.startsWith("[")) {
                val (inner, n) = Regex("\\[(.*)\\]×(\\d+)").matchEntire(p)!!.destructured
                val toks = Regex("[A-Z]+\\([^)]*\\)").findAll(inner).map { seg(it.value) }.toList()
                repeat(n.toInt()) { out += toks }
            } else {
                out += seg(p)
            }
        }
        return out
    }

    private fun actual(s: WorkoutSegment) = Seg(
        when (val t = s.speed) {
            is SpeedTarget.Ref -> t.ref.name
            is SpeedTarget.Fixed -> "FIX:" + Math.round(t.kmh * 1000)
        },
        s.durationSec, s.inclinePct,
    )

    @Test
    fun `every formula row of the spec tables matches the catalog segment by segment`() {
        val rows = rows()
        assertEquals(47, rows.size, "рядків з формулою в таблицях специфікації")
        val bad = ArrayList<String>()
        for (r in rows) {
            val w = WorkoutCatalog.byId(r.id)
            if (w == null) {
                bad += "${r.id} (рядок ${r.line}): немає в каталозі"
                continue
            }
            val segs = w.segments
            val wu = segs.first()
            val cd = segs.last()
            if (wu.type != SegmentKind.WARMUP || actual(wu).let { it.speed != "E" || it.incline != 0 }) bad += "${r.id}: розминка не E 0 %"
            if (cd.type != SegmentKind.COOLDOWN || actual(cd).let { it.speed != "E" || it.incline != 0 }) bad += "${r.id}: заминка не E 0 %"
            val core = segs.drop(1).dropLast(1).map(::actual)
            val expected = expand(r.formula)
            if (core != expected) bad += "${r.id} (рядок ${r.line}): $core != $expected"
            if (w.totalSeconds != r.totalSeconds) bad += "${r.id}: загалом ${w.totalSeconds} != ${r.totalSeconds}"
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /**
     * Попередження перед підвищенням (`ProgramEngine.upcoming`) рахується лише для сегментів за часом.
     * Бібліотека будує лише такі — закріплено тут для кожного тренування каталогу.
     */
    @Test
    fun `every library program segment is time based so the increase warning always applies`() {
        val speeds = PersonalSpeeds(SpeedRef.entries.associateWith { 30 + it.ordinal * 10 })
        for (w in WorkoutCatalog.ALL) {
            val ready = assertIs<Resolution.Ready>(WorkoutResolver.resolve(w, speeds, ProfileLimits(null, null)), w.id)
            assertTrue(ready.program.segments.all { it.length is SegmentLength.Time }, w.id)
            assertTrue(ready.program.warnBeforeIncreaseSeconds > 0, w.id)
        }
    }
}
