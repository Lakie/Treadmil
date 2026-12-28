package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.ProgramPause
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramPort
import io.github.lakie.treadmill.console.ProgramSegment
import io.github.lakie.treadmill.console.RampPolicy
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.SegmentLength
import io.github.lakie.treadmill.console.Telemetry
import org.junit.jupiter.api.Disabled
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло): бібліотека тренувань (docs/programs/workout-library-spec.md, f623710…9f1749d).
 *
 * Таблиця [SPEC] переписана вручну з тексту специфікації (розділи 5, 6) у власній нотації й
 * розбирається власним парсером, тож звірка не залежить ні від DSL каталогу, ні від
 * `SpecTablesTest` (той розбирає markdown). Рушій ламається випадковими кадрами й діями людини.
 *
 * Тести з `@Disabled("BUG-…")` падають на e57be88; опис і кроки — у звіті QA бібліотеки.
 */
class QaLibraryTest {
    // ---------------------------------------------------------------------------------------------
    // 1. Специфікація, переписана вручну
    // ---------------------------------------------------------------------------------------------

    /** [work] — робоча частина в нотації специфікації (`x` замість `×`); WU/CD — секунди. */
    private data class Spec(val id: String, val work: String, val total: String, val level: Level? = null, val wu: Int = 300, val cd: Int = 300)

    private val base = listOf(
        // 5.1
        Spec("start_12", "E(120)", "12:00", Level.L0),
        Spec("start_15", "W(300)", "15:00", Level.L0),
        Spec("start_20", "W(600)", "20:00", Level.L0),
        Spec("walk_25", "W(900)", "25:00", Level.L1),
        Spec("walk_30", "W(1200)", "30:00", Level.L1),
        Spec("recovery_20", "E(600)", "20:00", Level.L0),
        // 5.2
        Spec("walk_intervals_1", "[B(60),W(120)]x4", "22:00", Level.L1),
        Spec("walk_intervals_2", "[B(120),W(120)]x4", "26:00", Level.L2),
        Spec("walk_progressive", "W(300)+B(300)+W(120)+B(480)", "30:00", Level.L2),
        Spec("brisk_walk_30", "B(1200)", "30:00", Level.L2),
        Spec("iwt_adapted", "[W(180),B(180)]x5", "40:00", Level.L2),
        // 5.3
        Spec("incline_intro", "[W(120,1),W(180,0)]x2", "20:00", Level.L1),
        Spec("incline_3", "W(1200,3)", "30:00", Level.L2),
        Spec("incline_5", "W(1200,5)", "30:00", Level.L2),
        Spec("incline_8", "W(1200,8)", "30:00", Level.L3),
        Spec("hill_climb", "W(240,1)+W(240,2)+W(240,3)+W(240,4)+W(240,5)", "30:00", Level.L2),
        Spec("rolling_hills", "[W(120,1),W(120,4),W(60,2)]x4", "30:00", Level.L2),
        Spec("hill_pyramid", "W(180,1)+W(180,3)+W(180,5)+W(180,3)+W(180,1)", "25:00", Level.L2),
        Spec("protocol_12330", "FIX(1800,4.828032,12)", "40:00", Level.L4),
        // 5.4
        Spec("run_intro_1", "[J(30),W(150)]x5", "25:00", Level.L2),
        Spec("run_intro_2", "[J(60),W(120)]x6", "28:00", Level.L2),
        Spec("steady_run", "J(1200)", "30:00", Level.L3),
        Spec("endurance_run", "J(1800)", "40:00", Level.L3),
        Spec("aerobic_base", "W(1800)", "40:00", Level.L2),
        // 5.5 (* — WU(600), CD(300))
        Spec("tempo_intro", "[M(180),J(120)]x3", "25:00", Level.L3),
        Spec("tempo_run", "J(300)+T(900)", "30:00", Level.L4),
        Spec("hiit_30_60", "[H(30),E(60)]x6", "24:00", Level.L4, wu = 600),
        Spec("norwegian_4x4", "[H(240),W(180)]x3+H(240)", "40:00", Level.L4, wu = 600),
    )

    private val c25kWeeks = mapOf(
        1 to listOf("[J(60),W(90)]x7+J(60)" to "28:30"),
        2 to listOf("[J(90),W(120)]x5+J(90)" to "29:00"),
        3 to listOf("J(90)+W(90)+J(180)+W(180)+J(90)+W(90)+J(180)" to "25:00"),
        4 to listOf("J(180)+W(90)+J(300)+W(150)+J(180)+W(90)+J(300)" to "31:30"),
        5 to listOf("J(300)+W(180)+J(300)+W(180)+J(300)" to "31:00", "J(480)+W(300)+J(480)" to "31:00", "J(1200)" to "30:00"),
        6 to listOf("J(300)+W(180)+J(480)+W(180)+J(300)" to "34:00", "J(600)+W(180)+J(600)" to "33:00", "J(1500)" to "35:00"),
        7 to listOf("J(1500)" to "35:00"),
        8 to listOf("J(1680)" to "38:00"),
        9 to listOf("J(1800)" to "40:00"),
    )

    private val planOnly: List<Spec> = buildList {
        // 6.3
        add(Spec("iwt_short", "[W(180),B(180)]x3", "28:00", Level.L2))
        add(Spec("iwt_mid", "[W(180),B(180)]x4", "34:00", Level.L2))
        // 6.4: проміжні й планові рівні; C4–C6 — L3, C7–C13 — L4
        add(Spec("incline_1_10_plan", "W(600,1)", "20:00"))
        add(Spec("incline_1_20_plan", "W(1200,1)", "30:00"))
        add(Spec("incline_2_plan", "W(1200,2)", "30:00"))
        add(Spec("incline_4_plan", "W(1200,4)", "30:00"))
        add(Spec("incline_6_plan", "W(1200,6)", "30:00", Level.L3))
        add(Spec("incline_7_plan", "W(1200,7)", "30:00", Level.L3))
        for (n in 9..12) add(Spec("incline_${n}_plan", "W(1200,$n)", "30:00", Level.L4))
        add(Spec("incline_12_25_plan", "W(1500,12)", "35:00", Level.L4))
        add(Spec("incline_12_30_plan", "W(1800,12)", "40:00", Level.L4))
        // 6.5: 27 занять
        for ((week, rows) in c25kWeeks) {
            for (s in 1..3) {
                val (work, total) = if (rows.size == 1) rows[0] else rows[s - 1]
                add(Spec("c25k_w%02d_s%02d".format(week, s), work, total))
            }
        }
        // 6.6: усі рядки WU(600), CD(300); walking-варіант — M → B, суфікс _walk
        val prep = listOf(
            "intervals_prep_1" to ("[M(60),W(120)]x4" to "27:00"),
            "intervals_prep_2" to ("[M(120),W(120)]x4" to "31:00"),
            "intervals_prep_3" to ("[M(180),W(180)]x3" to "33:00"),
            "intervals_prep_4" to ("[M(240),W(180)]x2+M(240)" to "33:00"),
            "intervals_prep_5" to ("[M(240),W(180)]x3+M(240)" to "40:00"),
        )
        for ((id, p) in prep) {
            add(Spec(id, p.first, p.second, wu = 600))
            add(Spec(id + "_walk", p.first.replace("M(", "B("), p.second, wu = 600))
        }
        add(Spec("hiit_prep_1", "[M(30),W(90)]x4", "23:00", Level.L3, wu = 600))
        add(Spec("hiit_prep_2", "[M(30),W(60)]x6", "24:00", Level.L3, wu = 600))
    }

    /** (швидкість: літера або FIX:км/год, секунди, нахил). */
    private data class Seg(val speed: String, val sec: Int, val incline: Int)

    /** Власний розбір нотації розділу 4: `+`, `[..]xN`, `X(сек[,нахил])`, `FIX(сек,км/год,нахил)`. */
    private fun parse(formula: String): List<Seg> {
        val out = ArrayList<Seg>()
        for (part in splitTop(formula, '+')) {
            val p = part.trim()
            if (p.startsWith("[")) {
                val close = p.lastIndexOf(']')
                val times = p.substring(close + 1).removePrefix("x").toInt()
                val inner = splitTop(p.substring(1, close), ',').flatMap { parse(it) }
                repeat(times) { out += inner }
            } else {
                val name = p.substringBefore('(')
                val args = p.substringAfter('(').removeSuffix(")").split(',').map { it.trim() }
                out += if (name == "FIX") {
                    Seg("FIX:" + args[1].toDouble(), args[0].toInt(), args[2].toInt())
                } else {
                    Seg(name, args[0].toInt(), args.getOrNull(1)?.toInt() ?: 0)
                }
            }
        }
        return out
    }

    private fun splitTop(s: String, sep: Char): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        val cur = StringBuilder()
        for (c in s) {
            when {
                c == '[' || c == '(' -> depth++.also { cur.append(c) }
                c == ']' || c == ')' -> depth--.also { cur.append(c) }
                c == sep && depth == 0 -> parts += cur.toString().also { cur.setLength(0) }
                else -> cur.append(c)
            }
        }
        parts += cur.toString()
        return parts
    }

    private fun seconds(mmss: String): Int = mmss.substringBefore(':').toInt() * 60 + mmss.substringAfter(':').toInt()

    private fun expected(s: Spec): List<Seg> = listOf(Seg("E", s.wu, 0)) + parse(s.work) + Seg("E", s.cd, 0)

    private fun actual(w: Workout): List<Seg> = w.segments.map { seg ->
        when (val t = seg.speed) {
            is SpeedTarget.Ref -> Seg(t.ref.name, seg.durationSec, seg.inclinePct)
            is SpeedTarget.Fixed -> Seg("FIX:" + t.kmh, seg.durationSec, seg.inclinePct)
        }
    }

    @Test
    fun `my own notation table adds up to the totals written in the spec`() {
        for (s in base + planOnly) {
            assertEquals(seconds(s.total), expected(s).sumOf { it.sec }, "${s.id}: моя таблиця не сходиться з «Загалом»")
        }
    }

    @Test
    fun `every workout matches the hand-transcribed spec segment by segment`() {
        val problems = ArrayList<String>()
        for (s in base + planOnly) {
            val w = WorkoutCatalog.byId(s.id)
            if (w == null) {
                problems += "${s.id}: немає в каталозі"
                continue
            }
            val exp = expected(s)
            val act = actual(w)
            if (exp != act) problems += "${s.id}:\n  spec=$exp\n  code=$act"
            if (w.totalSeconds != seconds(s.total)) problems += "${s.id}: ${w.totalSeconds} с ≠ ${s.total}"
            if (s.level != null && w.level != s.level) problems += "${s.id}: рівень ${w.level} ≠ ${s.level}"
            if (w.segments.first().type != SegmentKind.WARMUP || w.segments.last().type != SegmentKind.COOLDOWN) problems += "${s.id}: не WU…CD"
            if (w.segments.drop(1).dropLast(1).any { it.type == SegmentKind.WARMUP || it.type == SegmentKind.COOLDOWN }) problems += "${s.id}: WU/CD усередині"
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `catalog has exactly the 28 base ids and exactly the plan-only ids of the spec - nothing extra`() {
        assertEquals(base.map { it.id }.toSet(), WorkoutCatalog.BASE.map { it.id }.toSet())
        assertEquals(28, WorkoutCatalog.BASE.size)
        assertEquals(planOnly.map { it.id }.toSet(), WorkoutCatalog.PLAN_ONLY.map { it.id }.toSet())
        assertEquals(WorkoutCatalog.ALL.size, WorkoutCatalog.ALL.map { it.id }.toSet().size, "дублікати ID")
        assertTrue(WorkoutCatalog.PLAN_ONLY.all { it.planOnly } && WorkoutCatalog.BASE.none { it.planOnly })
    }

    @Test
    fun `acceptance criteria of section 9`() {
        val wi = WorkoutCatalog.get("walk_intervals_1")
        assertEquals(10, wi.segments.size)
        assertEquals(1320, wi.totalSeconds)
        val iwt = WorkoutCatalog.get("iwt_adapted")
        assertEquals(1800, iwt.coreSeconds)
        assertEquals(2400, iwt.totalSeconds)
        val p = WorkoutCatalog.get("protocol_12330")
        assertEquals(1800, p.coreSeconds)
        assertEquals(2400, p.totalSeconds)
        val work = p.segments.single { it.type == SegmentKind.WORK }
        assertEquals(12, work.inclinePct)
        assertEquals(4.828032, assertIs<SpeedTarget.Fixed>(work.speed).kmh)
        val nor = WorkoutCatalog.get("norwegian_4x4")
        assertEquals(4, nor.segments.count { it.ref == SpeedRef.H })
        assertEquals(3, nor.segments.count { it.ref == SpeedRef.W && it.type != SegmentKind.WARMUP && it.type != SegmentKind.COOLDOWN })
        assertEquals(2400, nor.totalSeconds)
        val hiit = WorkoutCatalog.get("hiit_30_60")
        assertEquals(6, hiit.segments.count { it.ref == SpeedRef.H })
        assertEquals(6, hiit.segments.count { it.ref == SpeedRef.E && it.type != SegmentKind.WARMUP && it.type != SegmentKind.COOLDOWN })
        assertEquals(1440, hiit.totalSeconds)
        val c25k = WorkoutCatalog.ALL.map { it.id }.filter { it.startsWith("c25k_") }
        assertEquals((1..9).flatMap { w -> (1..3).map { "c25k_w%02d_s%02d".format(w, it) } }, c25k.sorted())
        assertEquals(listOf(SpeedRef.W, SpeedRef.J), WorkoutCatalog.get("aerobic_base").workChoice)
    }

    @Test
    fun `no workout has a negative incline, a zero segment or an incline above the treadmill range`() {
        for (w in WorkoutCatalog.ALL) {
            assertTrue(w.segments.all { it.durationSec > 0 && it.inclinePct in 0..Program.MAX_INCLINE }, w.id)
        }
    }

    // ---- Плани: склад етапів звіряється з таблицями розділу 6

    private fun levelIds(p: Plan, track: String = PlanCatalog.MAIN) = p.track(track).stages.map { st -> st.sessions.map { it.workoutId } }

    @Test
    fun `plans A and B are exactly the spec tables`() {
        assertEquals(
            listOf(
                listOf("start_12", "start_12", "start_15"), listOf("start_15", "start_20", "start_20"),
                listOf("start_20", "walk_25", "walk_25"), listOf("walk_25", "walk_30", "walk_30"),
            ),
            levelIds(PlanCatalog.A),
        )
        assertEquals(
            listOf(
                listOf("walk_30", "walk_intervals_1", "walk_intervals_1"), listOf("walk_intervals_1", "walk_intervals_2", "walk_intervals_2"),
                listOf("walk_intervals_2", "iwt_short", "iwt_short"), listOf("iwt_mid", "iwt_mid", "iwt_mid"),
                listOf("iwt_adapted", "walk_30", "iwt_adapted"),
            ),
            levelIds(PlanCatalog.B),
        )
    }

    @Test
    fun `plan C - intermediate steps between C1 and C2, 4 percent optional between C2 and C3, C13 optional, easy session in every stage`() {
        val stages = PlanCatalog.C.track(PlanCatalog.MAIN).stages
        assertEquals(
            listOf(
                "incline_intro", "incline_1_10_plan", "incline_1_20_plan", "incline_2_plan", "incline_3", "incline_4_plan", "incline_5",
                "incline_6_plan", "incline_7_plan", "incline_8", "incline_9_plan", "incline_10_plan", "incline_11_plan", "incline_12_plan",
                "incline_12_25_plan", "incline_12_30_plan", "protocol_12330",
            ),
            stages.map { it.sessions.first { s -> !s.easy }.workoutId },
        )
        assertEquals(setOf("incline_4_plan", "protocol_12330"), stages.filter { it.optional }.map { it.sessions[0].workoutId }.toSet())
        for (st in stages) {
            assertEquals(2, st.sessions.count { !it.easy }, st.code)
            assertEquals(listOf("walk_30", "recovery_20"), st.sessions.single { it.easy }.options, st.code)
        }
        // Робоча швидкість W не росте разом із нахилом: усі рівневі заняття C — лише W (крім опційного протоколу).
        for (st in stages.filter { !it.optional }) {
            val w = WorkoutCatalog.get(st.sessions[0].workoutId)
            assertEquals(setOf(SpeedRef.E, SpeedRef.W), w.speedRefs, w.id)
        }
        // Нахил і час не ростуть одночасно між сусідніми обов'язковими етапами.
        val mandatory = stages.filter { !it.optional }.map { WorkoutCatalog.get(it.sessions[0].workoutId) }
        for ((a, b) in mandatory.zipWithNext()) {
            assertFalse(b.maxInclinePct > a.maxInclinePct && b.coreSeconds > a.coreSeconds && a.id != "incline_intro" && a.id != "incline_1_10_plan", "${a.id} → ${b.id}")
        }
    }

    @Test
    fun `plan D and E follow the spec`() {
        val d = levelIds(PlanCatalog.D)
        assertEquals(listOf("run_intro_1", "run_intro_1", "run_intro_1"), d[0])
        assertEquals(listOf("run_intro_2", "run_intro_2", "run_intro_2"), d[1])
        assertEquals((1..9).map { w -> (1..3).map { "c25k_w%02d_s%02d".format(w, it) } }, d.drop(2))
        val e = PlanCatalog.E
        assertEquals((1..5).map { "intervals_prep_$it" } + "norwegian_4x4", e.track(PlanCatalog.MAIN).stages.map { it.sessions[0].workoutId })
        assertEquals((1..5).map { "intervals_prep_${it}_walk" } + "norwegian_4x4", e.track("walk").stages.map { it.sessions[0].workoutId })
        assertEquals((1..3).map { "intervals_prep_$it" } + listOf("hiit_prep_1", "hiit_prep_2", "hiit_30_60"), e.track("hiit").stages.map { it.sessions[0].workoutId })
        assertEquals(listOf("tempo_intro", "tempo_run"), e.track("tempo").stages.map { it.sessions[0].workoutId })
        for (t in e.tracks) {
            assertTrue(t.stages.last().optional, "${t.id}: останній (E6/HP3/T2) — опційний")
            assertTrue(t.stages.dropLast(1).none { it.optional }, t.id)
        }
        // Ходьба (B) не містить бігових посилань.
        for (st in e.track("walk").stages.dropLast(1)) {
            val refs = st.sessions.flatMap { it.options }.flatMap { WorkoutCatalog.get(it).speedRefs }.toSet()
            assertTrue(refs.none { it == SpeedRef.M || it == SpeedRef.J || it == SpeedRef.T }, "${st.code}: $refs")
        }
    }

    @Test
    fun `every plan workout id exists in the catalog`() {
        for (p in PlanCatalog.ALL) for (id in p.workoutIds) assertNotNull(WorkoutCatalog.byId(id), "${p.id}: $id")
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Резолвер: FIX, ліміти, L0
    // ---------------------------------------------------------------------------------------------

    private val speeds = PersonalSpeeds(mapOf(SpeedRef.E to 25, SpeedRef.W to 35, SpeedRef.B to 50, SpeedRef.J to 80, SpeedRef.M to 95, SpeedRef.H to 120, SpeedRef.T to 110))

    private fun ready(id: String, limits: ProfileLimits = ProfileLimits(null, null), hw: HardwareBounds = HardwareBounds.DEFAULT, choice: SpeedRef? = null, hr: IntRange? = null) =
        assertIs<Resolution.Ready>(WorkoutResolver.resolve(WorkoutCatalog.get(id), speeds, limits, choice, hr, hw))

    @Test
    fun `FIX 4,828032 is commanded as 4,8 and shown exactly, original kept without limits`() {
        val r = ready("protocol_12330")
        val work = r.program.segments.single { it.kind == SegmentKind.WORK }
        assertEquals(48, work.speedTenthsKmh)
        assertEquals(12, work.inclinePercent)
        assertEquals(Variant.ORIGINAL, r.variant)
        val label = WorkoutResolver.fixedLabel(SpeedTarget.Fixed(WorkoutCatalog.THREE_MPH_KMH))
        assertTrue(label.contains("4,828") && label.contains("3 mph") && label.contains("4,8"), label)
        assertEquals(49, SpeedTarget.Fixed(4.85001).tenths, "округлення до найближчого")
        assertEquals(48, SpeedTarget.Fixed(4.84999).tenths)
    }

    @Test
    fun `profile limits below FIX make it adapted, a treadmill below 12 percent makes the original unavailable`() {
        val lim = ready("protocol_12330", ProfileLimits(45, 10))
        val work = lim.program.segments.single { it.kind == SegmentKind.WORK }
        assertEquals(45, work.speedTenthsKmh)
        assertEquals(10, work.inclinePercent)
        assertEquals(Variant.ADAPTED, lim.variant)
        assertFalse(lim.originalUnavailable, "межа — профіль, не доріжка")
        val hw = ready("protocol_12330", hw = HardwareBounds(10, 220, 10))
        assertTrue(hw.originalUnavailable)
        assertEquals(10, hw.program.segments.maxOf { it.inclinePercent })
    }

    @Test
    fun `tiny and zero profile limits never produce a program target above the treadmill minimum or a negative incline`() {
        for (limit in listOf(0, 1, 5, 10, 11)) {
            for (w in WorkoutCatalog.ALL) {
                val r = assertIs<Resolution.Ready>(WorkoutResolver.resolve(w, speeds, ProfileLimits(limit, 0)), w.id)
                for (s in r.program.segments) {
                    assertTrue(s.speedTenthsKmh in Program.MIN_SPEED_TENTHS..maxOf(limit, Program.MIN_SPEED_TENTHS), "${w.id}@$limit: ${s.speedTenthsKmh}")
                    assertEquals(0, s.inclinePercent, "${w.id}: ліміт нахилу 0")
                }
                if (w.segments.any { (it.ref?.let { r2 -> speeds[r2] } ?: 0) > limit || it.inclinePct > 0 }) assertEquals(Variant.ADAPTED, r.variant, w.id)
            }
        }
    }

    @Test
    fun `only L0 workouts require confirmation of increases, every library program is ramped and warns`() {
        for (w in WorkoutCatalog.ALL) {
            val p = ready(w.id).program
            assertEquals(w.level == Level.L0, p.confirmIncreases, w.id)
            assertEquals(RampPolicy.LIBRARY, p.ramp, w.id)
            assertTrue(p.warnBeforeIncreaseSeconds > 0, w.id)
        }
        assertEquals(setOf("start_12", "start_15", "start_20", "recovery_20"), WorkoutCatalog.ALL.filter { it.level == Level.L0 }.map { it.id }.toSet())
    }

    @Test
    fun `heart rate zone goes only to the work part of aerobic_base`() {
        val zone = 110..130
        val a = ready("aerobic_base", hr = zone)
        assertTrue(a.program.segments.filter { it.kind == SegmentKind.WORK }.all { it.targetHrBpm == zone })
        assertTrue(a.program.segments.filter { it.kind != SegmentKind.WORK }.all { it.targetHrBpm == null })
        val j = ready("aerobic_base", choice = SpeedRef.J, hr = zone)
        assertEquals(80, j.program.segments.single { it.kind == SegmentKind.WORK }.speedTenthsKmh)
        assertTrue(ready("walk_30", hr = zone).program.segments.all { it.targetHrBpm == null })
    }

    @Test
    fun `ramp warnings appear for HIIT 30 seconds at a speed the belt cannot reach in half the interval`() {
        val r = ready("hiit_30_60")
        // E 2,5 → H 12,0: 10 кроків × 2 с = 20 с > 15 с.
        assertTrue(r.rampWarnings.isNotEmpty(), "${r.rampWarnings}")
        assertTrue(ready("walk_30").rampWarnings.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Рушій під випадковими кадрами
    // ---------------------------------------------------------------------------------------------

    private class Port : ProgramPort {
        val calls = ArrayList<String>()
        var code = ProgramEngine.RESULT_OK
        var stopLike = 0
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = ProgramEngine.RESULT_OK.also { calls += "start:$targetSpeedTenthsKmh/$targetInclinePercent" }
        override fun setSpeed(speedTenthsKmh: Int): Int = code.also { calls += "speed:$speedTenthsKmh"; if (speedTenthsKmh <= 0) stopLike++ }
        override fun setIncline(inclinePercent: Int): Int = code.also { calls += "incline:$inclinePercent" }
        override fun release() {
            calls += "release"
        }
    }

    private class Rig(val program: Program, var limits: ProfileLimits = ProfileLimits(null, null)) {
        var now = 1_000_000L
        val port = Port()
        val engine = ProgramEngine(port, { limits }, { now })
        var speed = 0
        var incline = 0
        var hr = 0
        var t = 0
        var sentSpeed = 0
        var sentIncline = 0

        fun frame(paused: Boolean = false, link: LinkStatus = LinkStatus.CONNECTED, belt: Belt = Belt.MOVING, hasStatus: Boolean = true) =
            Telemetry(link, belt, hasStatus = hasStatus, speedTenthsKmh = speed, inclinePercent = incline, elapsedSeconds = t, distanceMeters = t, heartRateBpm = hr, automaticSource = "program", automaticPaused = paused)

        fun begin() {
            engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
            assertEquals(ProgramEngine.RESULT_OK, engine.begin(program))
            sentSpeed = program.segments[0].speedTenthsKmh
            sentIncline = program.segments[0].inclinePercent
            engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN, speedTenthsKmh = 3, automaticSource = "program"))
            speed = sentSpeed
            incline = sentIncline
            engine.onTelemetry(frame())
            assertEquals(ProgramPhase.RUNNING, engine.status.phase)
        }

        /** Доріжка виконує останні прийняті команди. */
        fun follow() {
            for (c in port.calls) {
                if (c.startsWith("speed:")) speed = c.substringAfter(':').toInt()
                if (c.startsWith("incline:")) incline = c.substringAfter(':').toInt()
            }
        }

        fun tick(seconds: Int = 1, paused: Boolean = false) {
            repeat(seconds) {
                t++
                now += 1_000
                engine.onTelemetry(frame(paused))
                follow()
            }
        }

        fun speeds() = port.calls.filter { it.startsWith("speed:") }.map { it.substringAfter(':').toInt() }
    }

    private fun seg(sec: Int, speed: Int, incline: Int = 0, kind: SegmentKind = SegmentKind.WORK, hr: IntRange? = null) =
        ProgramSegment(SegmentLength.Time(sec), speed, incline, kind, hr)

    private fun prog(vararg s: ProgramSegment, confirm: Boolean = false) =
        Program("qa", "QA", "QA", s.toList(), builtIn = true, ramp = RampPolicy.LIBRARY, warnBeforeIncreaseSeconds = 10, confirmIncreases = confirm)

    /** L0, три підвищення поспіль: 2,5 → 5,0 → 8,0. */
    private val l0Stairs = prog(
        seg(30, 25, 0, SegmentKind.WARMUP), seg(30, 50, 1), seg(30, 80, 2), seg(30, 25, 0, SegmentKind.COOLDOWN), confirm = true,
    )

    @Test
    fun `L0 - without Increase nothing above the warmup is ever sent, also across a manual pause and resume`() {
        val r = Rig(l0Stairs)
        r.begin()
        r.port.calls.clear()
        r.tick(40)
        assertNotNull(r.engine.status.held, "підвищення утримано")
        r.engine.onTelemetry(r.frame(paused = true))
        assertEquals(ProgramPause.MANUAL, r.engine.status.pause)
        r.engine.resume()
        r.follow()
        r.tick(50)
        assertTrue(r.speeds().all { it <= 25 }, "${r.port.calls}")
        assertTrue(r.port.calls.filter { it.startsWith("incline:") }.all { it == "incline:0" }, "${r.port.calls}")
    }

    @Test
    @Disabled("BUG-28: «Відмовитися» під час утриманого підвищення L0 знімає утримання поточного сегмента")
    fun `BUG-28 L0 - Decline on the next increase while the current one is held does not release the held increase`() {
        val r = Rig(l0Stairs)
        r.begin()
        r.tick(50) // сегмент 1 (5,0 км/год) утримано на 2,5; за 10 с — попередження про 8,0
        assertNotNull(r.engine.status.held)
        assertNotNull(r.engine.status.upcoming)
        assertTrue(r.engine.declineIncrease())
        assertEquals(25, r.engine.status.targetSpeedTenthsKmh, "ціль поточного сегмента лишається утриманою")
        // Людина торкнулась клавіатури → пауза → «Продовжити».
        r.engine.onTelemetry(r.frame(paused = true))
        r.port.calls.clear()
        r.engine.resume()
        r.follow()
        r.tick(5)
        assertTrue(r.speeds().all { it <= 25 }, "без «Підвищити» швидкість не росте: ${r.port.calls}")
        assertTrue(r.port.calls.filter { it.startsWith("incline:") }.all { it == "incline:0" }, "${r.port.calls}")
    }

    @Test
    @Disabled("BUG-28: «Зменшити» під час утриманого підвищення L0 знімає утримання поточного сегмента")
    fun `BUG-28 L0 - Reduce on the next increase while the current one is held does not release the held increase`() {
        val r = Rig(l0Stairs)
        r.begin()
        r.tick(50)
        assertNotNull(r.engine.status.held)
        assertTrue(r.engine.reduceIncrease())
        assertEquals(25, r.engine.status.targetSpeedTenthsKmh, "ціль поточного сегмента лишається утриманою")
    }

    @Test
    fun `L0 - Reduce at the warning is the confirmation - the reduced increase goes through at the boundary without a second hold`() {
        val r = Rig(l0Stairs)
        r.begin()
        r.tick(22)
        assertNotNull(r.engine.status.upcoming)
        assertTrue(r.engine.reduceIncrease())
        r.port.calls.clear()
        r.tick(15)
        assertEquals(null, r.engine.status.held, "зменшене підвищення не утримується вдруге")
        assertEquals(37, r.engine.status.targetSpeedTenthsKmh, "половина підвищення 2,5 → 5,0")
        assertEquals(37, r.speed)
    }

    @Test
    fun `a declined target never outranks a profile limit lowered later`() {
        val r = Rig(prog(seg(30, 60, 3, SegmentKind.WARMUP), seg(30, 80, 5), seg(30, 25, 0, SegmentKind.COOLDOWN)))
        r.begin()
        r.tick(22)
        assertTrue(r.engine.declineIncrease())
        r.limits = ProfileLimits(40, 1)
        r.port.calls.clear()
        r.tick(20)
        // Лише вниз (кроками) до нового ліміту — ніколи вгору до відхиленої цілі чи вище за неї.
        val sp = listOf(60) + r.speeds()
        assertTrue(sp.zipWithNext().all { (x, y) -> y <= x }, "${r.port.calls}")
        assertEquals(40, sp.last())
        val inc = listOf(3) + r.port.calls.filter { it.startsWith("incline:") }.map { it.substringAfter(':').toInt() }
        assertTrue(inc.zipWithNext().all { (x, y) -> y <= x }, "${r.port.calls}")
        assertEquals(1, inc.last())
        assertEquals(40, r.engine.status.targetSpeedTenthsKmh)
    }

    @Test
    fun `an answered warning is not shown again for the same boundary`() {
        val r = Rig(prog(seg(30, 25, 0, SegmentKind.WARMUP), seg(30, 50, 1), seg(30, 25, 0, SegmentKind.COOLDOWN)))
        r.begin()
        r.tick(22)
        assertNotNull(r.engine.status.upcoming)
        assertTrue(r.engine.reduceIncrease())
        assertNull(r.engine.status.upcoming, "зменшене підвищення вже відповідь")
        assertFalse(r.engine.reduceIncrease(), "вдруге зменшувати нема чого")
        r.tick(3)
        assertNull(r.engine.status.upcoming)
    }

    @Test
    fun `L0 - Increase after the hold ramps to the planned target in steps of at most 1 km per h and 1 percent`() {
        val r = Rig(l0Stairs)
        r.begin()
        r.tick(31)
        assertNotNull(r.engine.status.held)
        r.port.calls.clear()
        r.engine.confirmIncrease()
        r.follow()
        r.tick(10)
        assertEquals(50, r.speed)
        assertEquals(1, r.incline)
        var last = 25
        for (s in r.speeds()) {
            assertTrue(s - last in 0..10, "${r.port.calls}")
            last = s
        }
    }

    private fun hrProgram() = prog(seg(30, 25, 0, SegmentKind.WARMUP), seg(60, 80, 0, hr = 120..140), seg(30, 25, 0, SegmentKind.COOLDOWN))

    @Test
    fun `heart rate missing, zero, out of range, from a lost link or stale - the increase is held, no command above the warmup`() {
        val cases = listOf<Pair<String, (Rig) -> Unit>>(
            "немає" to { r -> r.hr = 0 },
            "поза діапазоном" to { r -> r.hr = 250 },
            "29" to { r -> r.hr = 29 },
        )
        for ((name, set) in cases) {
            val r = Rig(hrProgram())
            r.begin()
            set(r)
            r.port.calls.clear()
            r.tick(40)
            assertTrue(r.speeds().all { it <= 25 }, "$name: ${r.port.calls}")
            assertNotNull(r.engine.status.held, name)
        }
        // Застарілий: останній валідний пульс за 6 с до межі сегмента.
        val r = Rig(hrProgram())
        r.begin()
        r.hr = 130
        r.tick(23)
        r.hr = 0
        r.port.calls.clear()
        r.tick(17)
        assertTrue(r.speeds().all { it <= 25 }, "застарілий: ${r.port.calls}")
        // Пульс у кадрах без зв'язку не рахується.
        val lost = Rig(hrProgram())
        lost.begin()
        lost.hr = 130
        repeat(40) {
            lost.t++
            lost.now += 1_000
            lost.engine.onTelemetry(lost.frame(link = LinkStatus.STALE))
            lost.engine.onTelemetry(lost.frame().copy(heartRateBpm = 0))
            lost.follow()
        }
        assertTrue(lost.speeds().all { it <= 25 }, "STALE: ${lost.port.calls}")
    }

    @Test
    fun `jumping heart rate never raises the target above the plan and never sends a zero speed`() {
        for (seed in 1..30) {
            val rnd = Random(seed)
            val r = Rig(hrProgram())
            r.begin()
            r.port.calls.clear()
            repeat(130) {
                r.hr = listOf(0, 60, 125, 200, 250, 135, 90).random(rnd)
                r.tick()
            }
            assertTrue(r.speeds().all { it in 10..80 }, "seed $seed: ${r.port.calls}")
            assertEquals(0, r.port.stopLike)
        }
    }

    /**
     * Властивість: випадкові кадри (LOST, STALE, без статусу, пауза доріжки), випадковий пульс,
     * випадкові дії людини. Інваріанти: жодної команди у PAUSED/FINISHED/IDLE з кадру; кожна команда
     * — не більше кроку від останньої відправленої (або від фактичної після «Продовжити»); не вище
     * плану з лімітами; без нульової швидкості.
     */
    @Test
    fun `random frames and human actions - commands only while running, ramped, within plan and limits`() {
        val programs = listOf("start_15", "walk_intervals_1", "hill_climb", "rolling_hills", "hiit_30_60", "norwegian_4x4", "aerobic_base", "c25k_w01_s01")
        for (seed in 1..60) {
            val rnd = Random(seed)
            val id = programs[seed % programs.size]
            val limits = if (rnd.nextBoolean()) ProfileLimits(null, null) else ProfileLimits(rnd.nextInt(10, 90), rnd.nextInt(0, 6))
            val w = WorkoutCatalog.get(id)
            val p = assertIs<Resolution.Ready>(WorkoutResolver.resolve(w, speeds, limits, hrZone = 110..140)).program
            val r = Rig(p, limits)
            r.begin()
            var lastSpeed = r.speed
            var lastIncline = r.incline
            repeat(600) {
                val phaseBefore = r.engine.status.phase
                r.port.calls.clear()
                val roll = rnd.nextInt(100)
                var human = false
                r.hr = if (rnd.nextInt(5) == 0) listOf(0, 250, rnd.nextInt(60, 180)).random(rnd) else r.hr
                when {
                    roll < 3 -> { r.engine.declineIncrease(); human = true }
                    roll < 5 -> { r.engine.reduceIncrease(); human = true }
                    roll < 7 -> { r.engine.resume(); human = true }
                    roll < 8 -> { r.engine.resumeEased(); human = true }
                    roll < 9 -> { r.engine.confirmIncrease(); human = true }
                    roll < 10 -> { r.speed = maxOf(10, r.speed - 5); r.t++; r.now += 1000; r.engine.onTelemetry(r.frame(paused = true)) }
                    roll < 13 -> { r.now += 1000; r.engine.onTelemetry(r.frame(link = LinkStatus.STALE)) }
                    roll < 15 -> { r.now += 1000; r.engine.onTelemetry(r.frame(hasStatus = false)) }
                    else -> { r.t += 1 + rnd.nextInt(2); r.now += 1000; r.engine.onTelemetry(r.frame()) }
                }
                val calls = r.port.calls.toList()
                if (!human) {
                    assertTrue(calls.isEmpty() || phaseBefore == ProgramPhase.RUNNING, "seed $seed $id: команда з кадру у фазі $phaseBefore: $calls")
                }
                val st = r.engine.status
                for (c in calls) {
                    val v = c.substringAfter(':').toIntOrNull() ?: continue
                    if (c.startsWith("speed:")) {
                        assertTrue(Math.abs(v - lastSpeed) <= 10 || Math.abs(v - r.speed) <= 10, "seed $seed $id: стрибок швидкості $lastSpeed/${r.speed} → $v")
                        assertTrue(v >= Program.MIN_SPEED_TENTHS || (limits.maxSpeedTenthsKmh ?: 99) < Program.MIN_SPEED_TENTHS, "seed $seed: $v")
                        limits.maxSpeedTenthsKmh?.let { assertTrue(v <= it, "seed $seed $id: $v > ліміт $it") }
                        assertTrue(v <= p.segments.maxOf { it.speedTenthsKmh }, "seed $seed $id: $v вище плану")
                        lastSpeed = v
                    }
                    if (c.startsWith("incline:")) {
                        assertTrue(Math.abs(v - lastIncline) <= 1 || Math.abs(v - r.incline) <= 1, "seed $seed $id: стрибок нахилу $lastIncline/${r.incline} → $v")
                        limits.maxInclinePercent?.let { assertTrue(v <= it, "seed $seed $id: нахил $v > ліміт $it") }
                        lastIncline = v
                    }
                }
                r.follow()
                assertEquals(0, r.port.stopLike)
                if (st.phase == ProgramPhase.FINISHED || st.phase == ProgramPhase.IDLE) return@repeat
            }
        }
    }

    @Test
    fun `random frames on L0 without Increase or Reduce - the speed and incline never go above the warmup`() {
        for (id in listOf("start_12", "start_15", "start_20", "recovery_20")) {
            for (seed in 1..40) {
                val rnd = Random(seed)
                val p = assertIs<Resolution.Ready>(WorkoutResolver.resolve(WorkoutCatalog.get(id), speeds, ProfileLimits(null, null))).program
                val r = Rig(p)
                r.begin()
                val first = p.segments[0]
                repeat(1500) {
                    r.port.calls.clear()
                    when (rnd.nextInt(100)) {
                        in 0..2 -> r.engine.declineIncrease()
                        in 3..4 -> r.engine.resume()
                        5 -> r.engine.resumeEased()
                        6 -> { r.t++; r.now += 1000; r.engine.onTelemetry(r.frame(paused = true)) }
                        in 7..9 -> { r.now += 1000; r.engine.onTelemetry(r.frame(link = LinkStatus.LOST)) }
                        else -> { r.t++; r.now += 1000; r.engine.onTelemetry(r.frame()) }
                    }
                    for (c in r.port.calls) {
                        if (c.startsWith("speed:")) assertTrue(c.substringAfter(':').toInt() <= first.speedTenthsKmh, "$id seed $seed: $c")
                        if (c.startsWith("incline:")) assertTrue(c.substringAfter(':').toInt() <= first.inclinePercent, "$id seed $seed: $c")
                    }
                    r.follow()
                }
            }
        }
    }

    @Test
    fun `PROFILE_LIMIT from the service pauses the program with LIMIT instead of retrying every second`() {
        val r = Rig(prog(seg(10, 25, 0, SegmentKind.WARMUP), seg(60, 60, 0), seg(10, 25, 0, SegmentKind.COOLDOWN)))
        r.begin()
        r.port.code = ProgramEngine.RESULT_PROFILE_LIMIT
        r.port.calls.clear()
        r.tick(15)
        assertEquals(ProgramPause.LIMIT, r.engine.status.pause)
        assertEquals(1, r.port.calls.count { it.startsWith("speed:") }, "${r.port.calls}")
    }

    @Test
    fun `a manual slow-down with Continue eased stays the ceiling for every later automatic segment`() {
        val r = Rig(prog(seg(10, 25, 0, SegmentKind.WARMUP), seg(60, 60, 2), seg(60, 40, 0), seg(60, 70, 4), seg(10, 25, 0, SegmentKind.COOLDOWN)))
        r.begin()
        r.tick(25)
        r.speed = 45
        r.incline = 1
        r.t++
        r.engine.onTelemetry(r.frame(paused = true))
        r.engine.resumeEased()
        r.port.calls.clear()
        r.tick(90)
        assertTrue(r.speeds().all { it <= 45 }, "${r.port.calls}")
        assertTrue(r.port.calls.filter { it.startsWith("incline:") }.all { it.substringAfter(':').toInt() <= 1 }, "${r.port.calls}")
        // Друге «полегшено» нижче — стеля опускається, а не повертається до першої.
        r.speed = 30
        r.t++
        r.engine.onTelemetry(r.frame(paused = true))
        r.engine.resumeEased()
        r.port.calls.clear()
        r.tick(40)
        assertTrue(r.speeds().all { it <= 30 }, "${r.port.calls}")
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Логіка плану
    // ---------------------------------------------------------------------------------------------

    private var nextId = 1L

    private fun entry(p: Plan, stage: Int, session: Int, status: SessionStatus = SessionStatus.COMPLETED_AS_PLANNED, fb: Feedback? = Feedback.OK, at: Long = 0, track: String = p.tracks.first().id) =
        PlanLogEntry(nextId++, p.id, track, stage, session, p.track(track).stages[stage].sessions[session].workoutId, status, fb, at, null)

    /** Виконати рекомендацію з відповіддю «Посильно». */
    private fun follow(p: Plan, log: MutableList<PlanLogEntry>, track: String = p.tracks.first().id): PlanRecommendation {
        val r = PlanLogic.recommend(p, track, log)
        log += entry(p, r.stageIndex, r.sessionIndex, track = track)
        return r
    }

    @Test
    fun `plan A done comfortably moves one session at a time and every stage once, then PLAN_DONE`() {
        val a = PlanCatalog.A
        val log = ArrayList<PlanLogEntry>()
        val visited = ArrayList<Pair<Int, Int>>()
        repeat(12) { visited += follow(a, log).let { it.stageIndex to it.sessionIndex } }
        assertEquals((0..3).flatMap { s -> (0..2).map { s to it } }, visited)
        assertEquals(PlanReason.PLAN_DONE, PlanLogic.recommend(a, PlanCatalog.MAIN, log).reason)
    }

    @Test
    fun `too hard, unwell and ended early repeat the same session and offer an easier stage - never move on`() {
        val a = PlanCatalog.A
        for ((status, fb, reason) in listOf(
            Triple(SessionStatus.COMPLETED_AS_PLANNED, Feedback.TOO_HARD, PlanReason.TOO_HARD),
            Triple(SessionStatus.ENDED_EARLY, Feedback.UNWELL, PlanReason.UNWELL),
            Triple(SessionStatus.ENDED_EARLY, Feedback.EASY, PlanReason.ENDED_EARLY),
            Triple(SessionStatus.ENDED_EARLY, null, PlanReason.ENDED_EARLY),
        )) {
            val log = mutableListOf(entry(a, 0, 0), entry(a, 0, 1), entry(a, 0, 2), entry(a, 1, 0), entry(a, 1, 1, status, fb))
            val r = PlanLogic.recommend(a, PlanCatalog.MAIN, log)
            assertEquals(1 to 1, r.stageIndex to r.sessionIndex, "$reason")
            assertEquals(reason, r.reason)
            assertEquals(0, r.easierStage)
        }
    }

    @Test
    fun `the next session is offered only after feedback, adapted completion does not count as comfortable`() {
        val a = PlanCatalog.A
        val noFb = PlanLogic.recommend(a, PlanCatalog.MAIN, listOf(entry(a, 0, 0, fb = null)))
        assertEquals(PlanReason.NEEDS_FEEDBACK, noFb.reason)
        assertEquals(0 to 0, noFb.stageIndex to noFb.sessionIndex)
        val adapted = listOf(entry(a, 0, 0), entry(a, 0, 1), entry(a, 0, 2, SessionStatus.COMPLETED_ADAPTED, Feedback.EASY))
        val r = PlanLogic.recommend(a, PlanCatalog.MAIN, adapted)
        assertEquals(PlanReason.REPEAT_STAGE, r.reason)
        assertEquals(0, r.stageIndex)
    }

    @Test
    fun `after too hard the stage needs two comfortable sessions in a row again`() {
        val a = PlanCatalog.A
        val log = mutableListOf(entry(a, 0, 0), entry(a, 0, 1), entry(a, 0, 2, fb = Feedback.TOO_HARD), entry(a, 0, 2))
        val r1 = PlanLogic.recommend(a, PlanCatalog.MAIN, log)
        assertEquals(PlanReason.REPEAT_STAGE, r1.reason)
        log += entry(a, r1.stageIndex, r1.sessionIndex)
        assertEquals(PlanReason.NEXT_STAGE, PlanLogic.recommend(a, PlanCatalog.MAIN, log).reason)
    }

    @Test
    fun `plan E - one interval session per stage visit, so every stage is done at least twice before moving on`() {
        val e = PlanCatalog.E
        val log = ArrayList<PlanLogEntry>()
        val stages = ArrayList<Int>()
        repeat(30) { stages += follow(e, log).stageIndex }
        // Кожен обов'язковий етап (0..4) — щонайменше 2 рівневі заняття (сесія 0).
        for (s in 0..4) assertTrue(log.count { it.stageIndex == s && it.sessionIndex == 0 } >= 2, "E${s + 1}: $stages")
        assertTrue(log.none { it.stageIndex == 5 }, "опційний E6 не пропонується сам")
        assertEquals(PlanReason.PLAN_DONE, PlanLogic.recommend(e, PlanCatalog.MAIN, log).reason)
        assertEquals(5, PlanLogic.recommend(e, PlanCatalog.MAIN, log).optionalStage)
    }

    @Test
    fun `plan C - easy sessions do not count, optional stages are only offered next to the mandatory one`() {
        val c = PlanCatalog.C
        val log = ArrayList<PlanLogEntry>()
        var r: PlanRecommendation
        do {
            r = follow(c, log)
        } while (r.stageIndex < 4 && log.size < 100)
        // Етап C2 (індекс 4) пройдено двічі комфортно → далі C3 (індекс 6), C2a — лише як опція.
        log += entry(c, 4, 1)
        log += entry(c, 4, 2)
        val next = PlanLogic.recommend(c, PlanCatalog.MAIN, log)
        assertEquals(6, next.stageIndex)
        assertEquals(5, next.optionalStage)
        // Легке заняття «Занадто важко» між двома комфортними рівневими: повтор легкого, не перехід.
        // «Занадто важко» на C3 — легший етап C2, а не опційний C2a.
        assertEquals(4, PlanLogic.recommend(c, PlanCatalog.MAIN, listOf(entry(c, 6, 0, fb = Feedback.TOO_HARD))).easierStage)
        val log2 = mutableListOf(entry(c, 0, 0), entry(c, 0, 1, fb = Feedback.TOO_HARD))
        assertEquals(0 to 1, PlanLogic.recommend(c, PlanCatalog.MAIN, log2).let { it.stageIndex to it.sessionIndex })
    }

    @Test
    fun `skipped sessions are not made up and do not count as comfortable`() {
        val a = PlanCatalog.A
        val allSkipped = listOf(entry(a, 0, 0, SessionStatus.SKIPPED, null), entry(a, 0, 1, SessionStatus.SKIPPED, null), entry(a, 0, 2, SessionStatus.SKIPPED, null))
        assertEquals(PlanReason.REPEAT_STAGE, PlanLogic.recommend(a, PlanCatalog.MAIN, allSkipped).reason)
        val skipMid = listOf(entry(a, 0, 0), entry(a, 0, 1, SessionStatus.SKIPPED, null))
        val r = PlanLogic.recommend(a, PlanCatalog.MAIN, skipMid)
        assertEquals(0 to 2, r.stageIndex to r.sessionIndex, "не подвійне, а наступне")
    }

    @Test
    fun `after a break - last comfortable session, not earlier than 14 days, and only a suggestion`() {
        val a = PlanCatalog.A
        val day = 24L * 3_600_000
        val log = listOf(entry(a, 0, 0, at = 0), entry(a, 0, 1, at = day), entry(a, 0, 2, fb = Feedback.TOO_HARD, at = 2 * day))
        assertNull(PlanLogic.afterBreak(a, PlanCatalog.MAIN, log, 2 * day + 13 * day))
        val r = assertNotNull(PlanLogic.afterBreak(a, PlanCatalog.MAIN, log, 2 * day + 15 * day))
        assertEquals(0 to 1, r.stageIndex to r.sessionIndex)
        assertEquals(PlanReason.AFTER_BREAK, r.reason)
        // Без комфортних — перший етап.
        val bad = listOf(entry(a, 2, 0, fb = Feedback.TOO_HARD, at = 0))
        assertEquals(0, assertNotNull(PlanLogic.afterBreak(a, PlanCatalog.MAIN, bad, 30 * day)).stageIndex)
    }

    @Test
    fun `entries of another plan or track never move this track`() {
        val e = PlanCatalog.E
        val other = listOf(entry(e, 0, 0, track = "walk"), entry(e, 0, 1, track = "walk"), entry(e, 0, 2, track = "walk"))
        val r = PlanLogic.recommend(e, PlanCatalog.MAIN, other)
        assertEquals(PlanReason.START, r.reason)
        assertEquals(0 to 0, r.stageIndex to r.sessionIndex)
    }

    @Test
    fun `choose allows repeat and rollback to any stage, rejects out-of-range`() {
        val c = PlanCatalog.C
        assertEquals(PlanReason.CHOSEN, PlanLogic.choose(c, PlanCatalog.MAIN, 0, 0).reason)
        assertEquals("protocol_12330", PlanLogic.choose(c, PlanCatalog.MAIN, 16, 0).workoutId)
        assertTrue(runCatching { PlanLogic.choose(c, PlanCatalog.MAIN, 17, 0) }.isFailure)
        assertTrue(runCatching { PlanLogic.choose(c, PlanCatalog.MAIN, 0, 3) }.isFailure)
    }
}
