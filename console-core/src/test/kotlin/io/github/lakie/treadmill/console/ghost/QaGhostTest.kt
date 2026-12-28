package io.github.lakie.treadmill.console.ghost

import io.github.lakie.treadmill.console.Sample
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Disabled

/**
 * QA (Ламайло): Ghost Runner. Власні оракули: лінійна інтерполяція й обернена до неї, гістерезис
 * лідера й позначки розриву на випадкових блуканнях розриву, пауза, коротший/довший привид,
 * порожні й биті семпли, розбивка по км, тексти підсумку.
 */
class QaGhostTest {
    private fun samples(vararg sm: Pair<Int, Int?>) = sm.map { (s, m) -> Sample(s, 0, 0, 0, m) }

    /** Випадкова траєкторія: секунди строго ростуть (кроки 1–5 с), метри не спадають (зокрема стоянки). */
    private fun randomTrack(rnd: Random, n: Int): Pair<IntArray, IntArray> {
        val s = IntArray(n)
        val m = IntArray(n)
        s[0] = rnd.nextInt(0, 3)
        m[0] = if (s[0] == 0) 0 else rnd.nextInt(0, 8)
        for (i in 1 until n) {
            s[i] = s[i - 1] + rnd.nextInt(1, 6)
            m[i] = m[i - 1] + (if (rnd.nextInt(6) == 0) 0 else rnd.nextInt(1, 20))
        }
        if (m.last() == 0) m[n - 1] = 1
        return s to m
    }

    private fun oracleAt(s: IntArray, m: IntArray, t: Double): Double = when {
        t <= s[0] -> if (s[0] <= 0) m[0].toDouble() else m[0] * (maxOf(t, 0.0) / s[0])
        t >= s.last() -> m.last().toDouble()
        else -> {
            val i = s.indexOfFirst { it > t }
            m[i - 1] + (m[i] - m[i - 1]) * (t - s[i - 1]) / (s[i] - s[i - 1])
        }
    }

    @Test
    fun `interpolation matches the oracle, timeAt is the first arrival and distanceAt inverts it`() {
        val rnd = Random(37)
        repeat(300) {
            val (s, m) = randomTrack(rnd, rnd.nextInt(2, 40))
            val track = assertNotNull(GhostTrack.of(s.indices.map { Sample(s[it], 0, 0, 0, m[it]) }.shuffled(rnd)))
            assertEquals(s.last(), track.durationSeconds)
            assertEquals(m.last(), track.distanceMeters)
            var t = -3.0
            while (t < s.last() + 5) {
                assertEquals(oracleAt(s, m, t), track.distanceAt(t), 1e-9, "t=$t")
                t += 0.37
            }
            var prev = -1.0
            for (d in 0..m.last()) {
                val at = assertNotNull(track.timeAt(d.toDouble()), "дистанція $d ≤ фінішу")
                assertTrue(at >= prev - 1e-9, "timeAt не спадає: $d → $at після $prev")
                prev = at
                assertEquals(d.toDouble(), track.distanceAt(at), 1e-6, "distanceAt(timeAt($d))")
                // Перше прибуття: на мить раніше привид ще не дійшов.
                if (at > 0.01) assertTrue(track.distanceAt(at - 0.01) < d + 1e-9)
            }
            assertNull(track.timeAt(m.last() + 0.5), "за фінішем — не дійшов")
        }
    }

    @Test
    fun `empty, distance-less, single, zero-distance and negative-second samples give no ghost`() {
        assertNull(GhostTrack.of(emptyList()))
        assertNull(GhostTrack.of(samples(0 to null, 1 to null, 2 to null)), "записи до етапу 5 — без дистанції")
        assertNull(GhostTrack.of(samples(5 to 20)), "одна точка")
        assertNull(GhostTrack.of(samples(0 to 0, 1 to 0, 2 to 0)), "полотно стояло")
        assertNull(GhostTrack.of(samples(-5 to 10, -1 to 20)), "від'ємні секунди відкинуто")
        assertNull(GhostTrack.of(samples(3 to 10, 3 to 20, 3 to 30)), "одна секунда тричі — одна точка")
        // Дистанція «назад» не зменшує траєкторію; дублікати секунди — береться перша.
        val t = assertNotNull(GhostTrack.of(samples(0 to 0, 10 to 50, 10 to 99, 20 to 40, 30 to 80)))
        assertEquals(50.0, t.distanceAt(20.0))
        assertEquals(80, t.distanceMeters)
    }

    @Test
    fun `pause - repeated active seconds keep the ghost and the gap still and raise no events`() {
        val track = GhostTrack.of((0..600).map { Sample(it, 0, 0, 0, it * 3) })!!
        val events = ArrayList<GhostEvent>()
        val race = GhostRace(track) { events += it }
        for (s in 0..100) race.onProgress(s, s * 3 + 20) // попереду на 20 м
        val before = events.toList()
        val st = race.status
        repeat(500) { race.onProgress(100, 320) } // пауза: лічильник руху стоїть
        assertEquals(before, events)
        assertEquals(st, race.status)
        assertEquals(300, race.status.ghostMeters)
    }

    @Test
    fun `shorter ghost waits at its finish and says so once, a longer ghost never finishes during the race`() {
        val short = GhostTrack.of((0..100).map { Sample(it, 0, 0, 0, it * 3) })!!
        val ev = ArrayList<GhostEvent>()
        val race = GhostRace(short) { ev += it }
        for (s in 0..400) race.onProgress(s, s * 2)
        assertEquals(1, ev.count { it is GhostEvent.GhostFinished })
        assertEquals(300, race.status.ghostMeters)
        assertTrue(race.status.ghostFinished)
        assertEquals(800, race.status.scaleMeters, "смужка — за більшою з двох дистанцій")
        // Ти пройшов його фінішну дистанцію (300 м на 150-й с) — обгін стоячого привида.
        assertTrue(ev.any { it is GhostEvent.Overtook })

        val long = GhostTrack.of((0..3600).map { Sample(it, 0, 0, 0, it * 3) })!!
        val ev2 = ArrayList<GhostEvent>()
        val race2 = GhostRace(long) { ev2 += it }
        for (s in 0..1800) race2.onProgress(s, s * 3)
        assertTrue(ev2.none { it is GhostEvent.GhostFinished })
        assertFalse(race2.status.ghostFinished)
        assertEquals(long.distanceMeters, race2.status.scaleMeters)
    }

    /**
     * Оракул подій на випадковому блуканні розриву: лідер міняється лише через ±5 м; перший лідер — без
     * події обгону; Gap — кожна нова позначка 50 м у бік збільшення, з нуля після зміни лідера.
     */
    @Test
    fun `overtake and gap-mark events match an independent hysteresis oracle on random gap walks`() {
        val rnd = Random(1937)
        val track = GhostTrack.of((0..20_000).map { Sample(it, 0, 0, 0, it * 3) })!!
        repeat(200) {
            val got = ArrayList<GhostEvent>()
            val race = GhostRace(track) { got += it }
            val want = ArrayList<GhostEvent>()
            var leader = 0
            var mark = 0
            var gap = 0
            for (s in 0..2_000) {
                gap += rnd.nextInt(-4, 5) * (if (rnd.nextInt(50) == 0) 15 else 1)
                race.onProgress(s, s * 3 + gap)
                assertEquals(gap, race.status.gapMeters)
                if (gap >= 5 && leader != 1) {
                    if (leader == -1) want += GhostEvent.Overtook(gap)
                    leader = 1
                    mark = 0
                } else if (gap <= -5 && leader != -1) {
                    if (leader == 1) want += GhostEvent.GhostOvertook(gap)
                    leader = -1
                    mark = 0
                }
                val m = abs(gap) / 50 * 50
                if (((gap > 0 && leader == 1) || (gap < 0 && leader == -1)) && m > mark) {
                    mark = m
                    want += GhostEvent.Gap(if (gap > 0) m else -m)
                }
            }
            assertEquals(want, got.filter { it !is GhostEvent.GhostFinished })
            // Знаки подій узгоджені з їхнім змістом.
            got.forEach { e ->
                when (e) {
                    is GhostEvent.Overtook -> assertTrue(e.gapMeters >= 5)
                    is GhostEvent.GhostOvertook -> assertTrue(e.gapMeters <= -5)
                    is GhostEvent.Gap -> assertTrue(abs(e.gapMeters) >= 50 && e.gapMeters % 50 == 0)
                    is GhostEvent.GhostFinished -> Unit
                }
            }
        }
    }

    @Test
    fun `km splits add up to the time on the common distance, one per full km, signs follow who is faster`() {
        val rnd = Random(381)
        repeat(100) {
            fun run(maxM: Int): GhostTrack {
                val out = ArrayList<Sample>()
                var m = 0
                var s = 0
                while (m < maxM) {
                    out += Sample(s, 0, 0, 0, m)
                    s++
                    m += rnd.nextInt(1, 5)
                }
                out += Sample(s, 0, 0, 0, m)
                return GhostTrack.of(out)!!
            }
            val own = run(rnd.nextInt(500, 6_000))
            val ghost = run(rnd.nextInt(500, 6_000))
            val c = assertNotNull(GhostComparison.of(own, ghost))
            assertEquals(minOf(own.distanceMeters, ghost.distanceMeters), c.commonMeters)
            assertEquals((1..c.commonMeters / 1000).toList(), c.splits.map { it.km })
            val km = c.commonMeters / 1000
            if (km > 0) {
                assertTrue(abs(c.splits.sumOf { it.ownSeconds } - own.timeAt(km * 1000.0)!!) <= km * 0.5 + 0.5)
                assertTrue(abs(c.splits.sumOf { it.ghostSeconds } - ghost.timeAt(km * 1000.0)!!) <= km * 0.5 + 0.5)
            }
            val ownT = own.timeAt(c.commonMeters.toDouble())!!
            val ghostT = ghost.timeAt(c.commonMeters.toDouble())!!
            assertEquals(Math.round(ghostT - ownT).toInt(), c.deltaSeconds)
            assertEquals(own.distanceMeters - ghost.distanceAt(own.durationSeconds.toDouble()).toInt(), c.deltaMeters)
        }
        // Спільної дистанції немає — порівнювати нічого (траєкторія без метрів не будується взагалі).
        val t = GhostTrack.of(samples(0 to 0, 10 to 40))!!
        assertEquals(0, GhostComparison.of(t, t)!!.deltaSeconds)
    }

    /**
     * BUG-37. Повільніший темп, але довше тренування: на спільних 3 км привид швидший на 60 с, а за
     * свій час ти пройшов на 2000 м **більше** (deltaMeters = +2000). Підсумок каже «Привид швидший
     * на 01:00 / 2000 м» — метри, які пройшов **ти**, приписано привиду. `GhostText.summary` бере
     * модуль обох чисел і одне слово «швидший» на обидва, хоча знаки різні.
     */
    @Disabled("BUG-37: GhostText.summary приписує привиду метри, які пройшов ти (знаки deltaSeconds і deltaMeters різні)")
    @Test
    fun `BUG-37 summary with a slower pace but a longer run does not credit your extra metres to the ghost`() {
        val ghost = GhostTrack.of((0..1200).map { Sample(it, 0, 0, 0, it * 5 / 2) })!! // 3 км за 20 хв
        val own = GhostTrack.of(
            (0..1260).map { Sample(it, 0, 0, 0, it * 3000 / 1260) } + (1261..2400).map { Sample(it, 0, 0, 0, 3000 + (it - 1260) * 2000 / 1140) },
        )!! // 3 км за 21 хв, далі ще 2 км
        val c = GhostComparison.of(own, ghost)!!
        assertEquals(-60, c.deltaSeconds)
        assertEquals(2000, c.deltaMeters)
        val text = GhostText.summary(c)
        assertFalse(text.startsWith("Привид") && text.contains("2000 м"), "«$text» — 2000 м пройшов ти, а не привид")
        assertFalse(GhostText.historyMark(WorkoutGhostMeta(1, "p", 2, 0L, c.deltaSeconds, c.deltaMeters)) { "01.01" }!!.contains("привид швидший на 01:00 / 2000 м"))
    }

    @Test
    fun `picker - only the same program, best is longest then fastest, distance pick skips runs that fell short`() {
        val cs = listOf(
            GhostCandidate(1, 100, 1800, 5000, "a"),
            GhostCandidate(2, 200, 1700, 5000, "a"),
            GhostCandidate(3, 300, 1700, 4000, "a"),
            GhostCandidate(4, 400, 1000, 9000, "b"),
            GhostCandidate(5, 500, 1000, 9000, null),
        )
        assertEquals(2L, GhostPicker.bestOf(cs, "a")!!.workoutId)
        assertEquals(3L, GhostPicker.lastOf(cs, "a")!!.workoutId)
        assertNull(GhostPicker.bestOf(cs, "c"))
        assertFalse(GhostPicker.shouldOffer(cs, null), "вільний біг — не «та сама програма»")
        assertFalse(GhostPicker.shouldOffer(cs, "c"))
        val slowLong = GhostTrack.of((0..2000).map { Sample(it, 0, 0, 0, it * 2) })!!
        val fastShort = GhostTrack.of((0..300).map { Sample(it, 0, 0, 0, it * 4) })!!
        val pick = GhostPicker.bestForDistance(listOf(cs[0] to slowLong, cs[1] to fastShort), 1000)
        assertEquals(2L, pick!!.first.workoutId, "1 км: 250 с проти 500 с")
        assertEquals(1L, GhostPicker.bestForDistance(listOf(cs[0] to slowLong, cs[1] to fastShort), 2000)!!.first.workoutId, "короткий до 2 км не дійшов")
        assertNull(GhostPicker.bestForDistance(listOf(cs[1] to fastShort), 5000))
    }
}
