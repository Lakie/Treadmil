package io.github.lakie.treadmill.console

import io.github.lakie.treadmill.console.ghost.GhostCandidate
import io.github.lakie.treadmill.console.ghost.GhostComparison
import io.github.lakie.treadmill.console.ghost.GhostEvent
import io.github.lakie.treadmill.console.ghost.GhostPicker
import io.github.lakie.treadmill.console.ghost.GhostRace
import io.github.lakie.treadmill.console.ghost.GhostStatus
import io.github.lakie.treadmill.console.ghost.GhostText
import io.github.lakie.treadmill.console.ghost.GhostTrack
import io.github.lakie.treadmill.console.ghost.KmSplit
import io.github.lakie.treadmill.console.ghost.WorkoutGhostMeta
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GhostTest {
    /** Рівний біг: [mps10] — десяті м/с, [seconds] секунд. */
    private fun even(seconds: Int, mps10: Int) = (0..seconds).map { Sample(it, 0, 0, 0, it * mps10 / 10) }

    @Test
    fun `position is interpolated between samples and stays at the finish after the ghost ends`() {
        val track = assertNotNull(GhostTrack.of(listOf(Sample(0, 0, 0, 0, 0), Sample(10, 0, 0, 0, 30), Sample(20, 0, 0, 0, 50))))
        assertEquals(15.0, track.distanceAt(5.0))
        assertEquals(40.0, track.distanceAt(15.0))
        assertEquals(50.0, track.distanceAt(99.0), "коротший привид стоїть на фініші")
        assertEquals(15.0, track.timeAt(40.0))
        assertNull(track.timeAt(51.0))
    }

    @Test
    fun `records without distance or with garbage give no ghost, duplicates and steps back are skipped`() {
        assertNull(GhostTrack.of(listOf(Sample(0, 0, 0, 0, null), Sample(1, 0, 0, 0, null))))
        val t = assertNotNull(GhostTrack.of(listOf(Sample(0, 0, 0, 0, 0), Sample(1, 0, 0, 0, 3), Sample(1, 0, 0, 0, 99), Sample(2, 0, 0, 0, 2), Sample(3, 0, 0, 0, 9))))
        assertEquals(3, t.durationSeconds)
        assertEquals(3.0, t.distanceAt(2.0), "дистанція не спадає")
    }

    @Test
    fun `gap, lead changes with hysteresis and gap marks go to the voice listener`() {
        val events = ArrayList<GhostEvent>()
        val race = GhostRace(assertNotNull(GhostTrack.of(even(600, 25))), { events += it })
        // Спершу ти повільніше (2,0 м/с), потім швидше (3,0 м/с).
        var m = 0
        for (s in 1..200) { m += 2; race.onProgress(s, m) }
        assertTrue(race.status.gapMeters < 0)
        assertTrue(events.any { it is GhostEvent.Gap && it.gapMeters == -50 })
        assertTrue(events.none { it is GhostEvent.GhostOvertook }, "першого лідера не оголошуємо як обгін")
        for (s in 201..600) { m += 3; race.onProgress(s, m) }
        assertTrue(race.status.gapMeters > 0)
        assertEquals(1, events.count { it is GhostEvent.Overtook })
        assertEquals(1, events.count { it is GhostEvent.GhostFinished })
        assertTrue(race.status.ghostFinished)
    }

    @Test
    fun `jitter around zero does not spam lead changes`() {
        val events = ArrayList<GhostEvent>()
        val race = GhostRace(assertNotNull(GhostTrack.of(even(100, 30))), { events += it })
        race.onProgress(10, 40) // ти попереду на 10
        for (s in 11..60) race.onProgress(s, s * 3 + if (s % 2 == 0) 3 else -3)
        assertEquals(0, events.count { it is GhostEvent.GhostOvertook || it is GhostEvent.Overtook })
    }

    @Test
    fun `pause - the ghost waits while the active time does not run`() {
        val race = GhostRace(assertNotNull(GhostTrack.of(even(300, 30))))
        race.onProgress(100, 300)
        repeat(30) { race.onProgress(100, 300) } // полотно стоїть: секунди руху не йдуть
        assertEquals(0, race.status.gapMeters)
        assertEquals(300, race.status.ghostMeters)
    }

    @Test
    fun `comparison - time on the common distance, metres at own time, per km splits`() {
        val own = assertNotNull(GhostTrack.of(even(1000, 30))) // 3 км за 1000 с
        val ghost = assertNotNull(GhostTrack.of(even(1200, 25))) // 3 км за 1200 с
        val c = assertNotNull(GhostComparison.of(own, ghost))
        assertEquals(200, c.deltaSeconds)
        assertEquals(3000 - 2500, c.deltaMeters)
        assertEquals(listOf(1, 2, 3), c.splits.map { it.km })
        assertTrue(c.splits.all { it.ownSeconds in 333..334 && it.ghostSeconds == 400 })
        // Різні тривалості: привид коротший (1 км) — спільна дистанція 1 км.
        val short = assertNotNull(GhostComparison.of(own, assertNotNull(GhostTrack.of(even(500, 20)))))
        assertEquals(1000, short.commonMeters)
        assertEquals(500 - 333, short.deltaSeconds)
    }

    @Test
    fun `picker - best and last of the same program, best time on a distance, offer only with a previous run`() {
        val c = listOf(
            GhostCandidate(1, 1_000, 1800, 4000, "intervals"),
            GhostCandidate(2, 2_000, 1800, 4200, "intervals"),
            GhostCandidate(3, 3_000, 1800, 4100, "intervals"),
            GhostCandidate(4, 4_000, 900, 3000, null),
        )
        assertEquals(3, GhostPicker.lastOf(c, "intervals")?.workoutId)
        assertEquals(2, GhostPicker.bestOf(c, "intervals")?.workoutId)
        assertTrue(GhostPicker.shouldOffer(c, "intervals"))
        assertTrue(!GhostPicker.shouldOffer(c, "hills") && !GhostPicker.shouldOffer(c, null))
        val tracks = listOf(c[0] to GhostTrack.of(even(1000, 30))!!, c[3] to GhostTrack.of(even(1000, 35))!!, c[1] to GhostTrack.of(even(100, 50))!!)
        assertEquals(4, GhostPicker.bestForDistance(tracks, 2000)?.first?.workoutId, "той, що не дійшов, не береться")
        assertEquals(listOf(2L, 3L, 1L, 4L), GhostPicker.sorted(c, GhostPicker.SortBy.DISTANCE).map { it.workoutId })
    }

    @Test
    fun `texts for screen, thin panel, summary and history`() {
        assertEquals("Привид: +35 м попереду", GhostText.line(GhostStatus(35, 535, 500, false, 3000)))
        assertEquals("Привид: −12 м позаду · привид фінішував", GhostText.line(GhostStatus(-12, 488, 500, true, 500)))
        assertEquals("+35 м", GhostText.short(GhostStatus(35, 0, 0, false, 1)))
        assertEquals("−12 м", GhostText.short(GhostStatus(-12, 0, 0, false, 1)))
        val win = GhostComparison(72, 210, 3000, listOf(KmSplit(1, 333, 400)))
        assertEquals("Ти випередив себе на 01:12 / 210 м", GhostText.summary(win))
        assertEquals("Привид швидший на 00:40 / 95 м", GhostText.summary(GhostComparison(-40, -95, 3000, emptyList())))
        assertEquals(listOf("1 км: 05:33 проти 06:40 (−01:07)"), GhostText.splits(win))
        assertEquals(
            "з привидом (тренування від 12.12) · ти випередив себе на 01:12 / 210 м",
            GhostText.historyMark(WorkoutGhostMeta(2, null, 1, 7, 72, 210)) { "12.12" },
        )
        assertNull(GhostText.historyMark(WorkoutGhostMeta(2, "x")) { "" }, "без привида — без позначки")
    }

    @Test
    fun `the ghost module never touches the treadmill - no ITreadmill, no commands`() {
        val dir = File("src/main/kotlin/io/github/lakie/treadmill/console/ghost")
        val app = listOf("console/GhostRuntime.kt", "ui/GhostViews.kt").map { File("../app/src/main/kotlin/io/github/lakie/treadmill/app/$it") }
        val files = dir.listFiles().orEmpty().filter { it.extension == "kt" } + app.filter { it.exists() }
        assertTrue(files.size >= 6)
        val forbidden = Regex("""ITreadmill|TreadmillPort|ProgramPort|ConsoleController|setSpeed|setIncline|\bstart\(|\bstop\(|CommandFrame|TreadmillLink|\.controller\b|startProgram|startWorkout|resumeProgram|cancelProgram""")
        for (f in files) {
            val code = f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            assertNull(forbidden.find(code)?.value, "${f.name}: привид не керує доріжкою")
        }
    }
}
