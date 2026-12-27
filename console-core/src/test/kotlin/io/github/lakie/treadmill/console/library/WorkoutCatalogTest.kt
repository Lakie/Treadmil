package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.library.SpeedRef.B
import io.github.lakie.treadmill.console.library.SpeedRef.E
import io.github.lakie.treadmill.console.library.SpeedRef.H
import io.github.lakie.treadmill.console.library.SpeedRef.J
import io.github.lakie.treadmill.console.library.SpeedRef.M
import io.github.lakie.treadmill.console.library.SpeedRef.W
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Розділ 9 специфікації: каталог, тривалості, C25K, ID планів, рекомендації. */
class WorkoutCatalogTest {
    private fun w(id: String) = WorkoutCatalog.get(id)

    /** Робоча частина: (швидкість, секунди, нахил) без WU/CD. */
    private fun core(id: String) = w(id).segments.filter { it.type != SegmentKind.WARMUP && it.type != SegmentKind.COOLDOWN }
        .map { Triple(it.ref, it.durationSec, it.inclinePct) }

    @Test
    fun `the catalog has the 28 base workouts of section 5 with unique ids`() {
        val ids = listOf(
            "start_12", "start_15", "start_20", "walk_25", "walk_30", "recovery_20",
            "walk_intervals_1", "walk_intervals_2", "walk_progressive", "brisk_walk_30", "iwt_adapted",
            "incline_intro", "incline_3", "incline_5", "incline_8", "hill_climb", "rolling_hills", "hill_pyramid", "protocol_12330",
            "run_intro_1", "run_intro_2", "steady_run", "endurance_run", "aerobic_base",
            "tempo_intro", "tempo_run", "hiit_30_60", "norwegian_4x4",
        )
        assertEquals(ids, WorkoutCatalog.BASE.map { it.id })
        assertEquals(WorkoutCatalog.ALL.size, WorkoutCatalog.ALL.map { it.id }.toSet().size)
        assertTrue(WorkoutCatalog.BASE.none { it.planOnly } && WorkoutCatalog.PLAN_ONLY.all { it.planOnly })
    }

    @Test
    fun `every workout lasts exactly as declared in the spec table`() {
        for (x in WorkoutCatalog.ALL) assertEquals(x.declaredSeconds, x.totalSeconds, x.id)
    }

    @Test
    fun `every workout starts with an easy warm-up and ends with a cooldown at E and 0 percent`() {
        val longWarmup = setOf("hiit_30_60", "norwegian_4x4", "hiit_prep_1", "hiit_prep_2") +
            (1..5).flatMap { listOf("intervals_prep_$it", "intervals_prep_${it}_walk") }
        for (x in WorkoutCatalog.ALL) {
            val first = x.segments.first()
            val last = x.segments.last()
            assertEquals(SegmentKind.WARMUP, first.type, x.id)
            assertEquals(SegmentKind.COOLDOWN, last.type, x.id)
            assertEquals(listOf(E, E), listOf(first.ref, last.ref), x.id)
            assertEquals(listOf(0, 0), listOf(first.inclinePct, last.inclinePct), x.id)
            assertEquals(if (x.id in longWarmup) 600 else 300, first.durationSec, x.id)
            assertEquals(300, last.durationSec, x.id)
            assertTrue(x.segments.all { it.inclinePct in 0..15 }, x.id)
            assertTrue(x.segments.count { it.type == SegmentKind.WARMUP || it.type == SegmentKind.COOLDOWN } == 2, x.id)
        }
    }

    @Test
    fun `walk_intervals_1 has 10 segments and 1320 s`() {
        val x = w("walk_intervals_1")
        assertEquals(10, x.segments.size)
        assertEquals(1320, x.totalSeconds)
        assertEquals(listOf(Triple(B, 60, 0), Triple(W, 120, 0)).let { p -> List(4) { p }.flatten() }, core("walk_intervals_1"))
        assertEquals(List(4) { listOf(SegmentKind.WORK, SegmentKind.RECOVERY) }.flatten(), x.segments.drop(1).dropLast(1).map { it.type })
    }

    @Test
    fun `iwt_adapted has a 30 min core and 40 min in total`() {
        val x = w("iwt_adapted")
        assertEquals(1800, x.coreSeconds)
        assertEquals(2400, x.totalSeconds)
        assertEquals(List(5) { listOf(Triple(W, 180, 0), Triple(B, 180, 0)) }.flatten(), core("iwt_adapted"))
    }

    @Test
    fun `protocol_12330 is 1800 s at 12 percent and exactly 3 mph before rounding`() {
        val x = w("protocol_12330")
        assertEquals(1800, x.coreSeconds)
        assertEquals(2400, x.totalSeconds)
        val work = x.segments.single { it.type == SegmentKind.WORK }
        assertEquals(12, work.inclinePct)
        val fix = work.speed as SpeedTarget.Fixed
        assertEquals(4.828032, fix.kmh)
        assertEquals(48, fix.tenths, "команда до кроку 0,1 км/год")
        assertEquals(Origin.PROTOCOL, x.origin)
        assertEquals(Level.L4, x.level)
    }

    @Test
    fun `norwegian_4x4 has exactly 4 intense bouts, 3 recoveries and 2400 s`() {
        val x = w("norwegian_4x4")
        val core = x.segments.drop(1).dropLast(1)
        assertEquals(4, core.count { it.ref == H && it.type == SegmentKind.WORK && it.durationSec == 240 })
        assertEquals(3, core.count { it.type == SegmentKind.RECOVERY && it.durationSec == 180 })
        assertEquals(7, core.size)
        assertEquals(2400, x.totalSeconds)
        assertEquals(600, x.segments.first().durationSec)
    }

    @Test
    fun `hiit_30_60 has 6 pairs and 1440 s`() {
        val x = w("hiit_30_60")
        assertEquals(List(6) { listOf(Triple(H, 30, 0), Triple(E, 60, 0)) }.flatten(), core("hiit_30_60"))
        assertEquals(1440, x.totalSeconds)
    }

    /** Таблиця 6.5, записана незалежно від DSL: ("J"/"W", секунди) робочої частини, загалом. */
    private val c25kTable: Map<Int, List<Pair<String, String>>> = run {
        fun rep(n: Int, vararg p: String) = List(n) { p.toList() }.flatten()
        mapOf(
            1 to List(3) { (rep(7, "J60", "W90") + "J60").joinToString(" ") to "28:30" },
            2 to List(3) { (rep(5, "J90", "W120") + "J90").joinToString(" ") to "29:00" },
            3 to List(3) { "J90 W90 J180 W180 J90 W90 J180" to "25:00" },
            4 to List(3) { "J180 W90 J300 W150 J180 W90 J300" to "31:30" },
            5 to listOf("J300 W180 J300 W180 J300" to "31:00", "J480 W300 J480" to "31:00", "J1200" to "30:00"),
            6 to listOf("J300 W180 J480 W180 J300" to "34:00", "J600 W180 J600" to "33:00", "J1500" to "35:00"),
            7 to List(3) { "J1500" to "35:00" },
            8 to List(3) { "J1680" to "38:00" },
            9 to List(3) { "J1800" to "40:00" },
        )
    }

    @Test
    fun `couch to 5K has 27 sessions with the exact NHS timings`() {
        val ids = (1..9).flatMap { wk -> (1..3).map { s -> "c25k_w%02d_s%02d".format(wk, s) } }
        assertEquals(27, ids.size)
        assertEquals(ids, WorkoutCatalog.ALL.filter { it.id.startsWith("c25k_") }.map { it.id })
        for ((week, sessions) in c25kTable) {
            sessions.forEachIndexed { i, (parts, total) ->
                val id = "c25k_w%02d_s%02d".format(week, i + 1)
                val expected = parts.split(' ').map { Triple(if (it[0] == 'J') J else W, it.substring(1).toInt(), 0) }
                assertEquals(expected, core(id), id)
                val (m, s) = total.split(':').map { it.toInt() }
                assertEquals(m * 60 + s, w(id).totalSeconds, id)
                assertEquals(300, w(id).segments.first().durationSec, id)
            }
        }
    }

    @Test
    fun `all plan ids exist and every plan workout is in the catalog`() {
        assertEquals(listOf("A", "B", "C", "D", "E"), PlanCatalog.ALL.map { it.letter })
        val extra = listOf(
            "iwt_short", "iwt_mid", "incline_1_10_plan", "incline_1_20_plan", "incline_2_plan", "incline_4_plan",
            "incline_6_plan", "incline_7_plan", "incline_9_plan", "incline_10_plan", "incline_11_plan", "incline_12_plan",
            "incline_12_25_plan", "incline_12_30_plan", "hiit_prep_1", "hiit_prep_2",
        ) + (1..5).flatMap { listOf("intervals_prep_$it", "intervals_prep_${it}_walk") }
        for (id in extra) assertNotNull(WorkoutCatalog.byId(id), id)
        for (p in PlanCatalog.ALL) for (id in p.workoutIds) assertNotNull(WorkoutCatalog.byId(id), "${p.id}: $id")
        // Кожне додаткове ID використовується хоча б одним планом.
        val used = PlanCatalog.ALL.flatMap { it.workoutIds }.toSet()
        for (x in WorkoutCatalog.PLAN_ONLY) assertTrue(x.id in used, x.id)
    }

    @Test
    fun `plan C intermediate steps have the specified profiles and durations`() {
        assertEquals(listOf(Triple(W, 600, 1)), core("incline_1_10_plan"))
        assertEquals(1200, w("incline_1_10_plan").totalSeconds)
        assertEquals(listOf(Triple(W, 1200, 1)), core("incline_1_20_plan"))
        assertEquals(listOf(Triple(W, 1200, 2)), core("incline_2_plan"))
        assertEquals(listOf(Triple(W, 1200, 4)), core("incline_4_plan"))
        assertEquals(listOf(Triple(W, 1500, 12)), core("incline_12_25_plan"))
        assertEquals(2100, w("incline_12_25_plan").totalSeconds)
        assertEquals(2400, w("incline_12_30_plan").totalSeconds)
        val stages = PlanCatalog.C.tracks.single().stages
        assertEquals("incline_2_plan", stages.single { it.code == "C1c" }.sessions[0].workoutId, "2 % — між C1 і C2 (notes.md)")
        assertTrue(stages.single { it.code == "C2a" }.optional)
        assertTrue(stages.single { it.code == "C13" }.optional)
        for (s in stages) assertTrue(s.sessions[1].easy && s.sessions[1].options == listOf("walk_30", "recovery_20"), s.code)
        // C4–C6 — L3, C7–C13 — L4 (розділ 6.4).
        for (code in listOf("C4", "C5", "C6")) assertEquals(Level.L3, stages.single { it.code == code }.level(), code)
        for (code in listOf("C7", "C8", "C9", "C10", "C11", "C12", "C13")) assertEquals(Level.L4, stages.single { it.code == code }.level(), code)
    }

    @Test
    fun `plan E walking variants replace every M with B and keep the timings`() {
        for (i in 1..5) {
            val run = w("intervals_prep_$i")
            val walk = w("intervals_prep_${i}_walk")
            assertTrue(walk.segments.none { it.ref == M }, walk.id)
            assertEquals(run.segments.map { if (it.ref == M) it.copy(speed = SpeedTarget.Ref(B)) else it }, walk.segments, walk.id)
            assertEquals(run.totalSeconds, walk.totalSeconds)
        }
        assertEquals(List(4) { listOf(Triple(M, 30, 0), Triple(W, 90, 0)) }.flatten(), core("hiit_prep_1"))
        assertEquals(List(6) { listOf(Triple(M, 30, 0), Triple(W, 60, 0)) }.flatten(), core("hiit_prep_2"))
    }

    @Test
    fun `plan D runs intro sessions then 27 couch to 5K sessions`() {
        val stages = PlanCatalog.D.tracks.single().stages
        assertEquals(listOf("D1", "D2") + (1..9).map { "W$it" }, stages.map { it.code })
        assertEquals(27, stages.drop(2).sumOf { it.sessions.size })
    }

    @Test
    fun `L0 and unknown level get First Steps and Plan A only`() {
        for (level in listOf(null, Level.L0)) {
            val s = Recommender.suggest(level)
            assertEquals("start_12", s.workouts.first().id)
            assertEquals(listOf(PlanCatalog.A), s.plans)
            assertTrue(s.workouts.all { it.level == Level.L0 })
        }
    }

    @Test
    fun `high inclines, fast running, HIIT and 4x4 are never suggested automatically`() {
        val banned = setOf("hiit_30_60", "norwegian_4x4", "tempo_run", "tempo_intro", "protocol_12330")
        for (level in Level.entries) {
            val s = Recommender.suggest(level)
            for (x in s.workouts) {
                assertTrue(x.id !in banned, "$level: ${x.id}")
                assertTrue(x.maxInclinePct < 9, "$level: ${x.id} — 9–12 % приховані з початкових рекомендацій")
                assertTrue(x.speedRefs.none { it == H || it == SpeedRef.T || it == M }, "$level: ${x.id}")
            }
        }
        assertTrue(WorkoutCatalog.ALL.filter { it.maxInclinePct in 9..12 }.none(Recommender::autoAllowed))
    }

    @Test
    fun `browsing filters by category and level`() {
        val l1 = WorkoutCatalog.browse(Category.INCLINE, Level.L1)
        assertTrue(l1.isNotEmpty() && l1.all { it.level <= Level.L1 && it.inCategory(Category.INCLINE) })
        assertEquals(setOf("iwt_adapted", "protocol_12330", "norwegian_4x4"), WorkoutCatalog.browse(Category.PROTOCOLS, null).map { it.id }.toSet())
    }
}
