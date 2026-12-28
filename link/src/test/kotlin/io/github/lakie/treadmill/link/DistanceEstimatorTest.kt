package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * R804, збірка 1157 (`docs/hardware/console-r804/tablet-run-2026-12-28/`): 9 хв на 4,0 км/год,
 * пульт дає час і калорії, а дистанцію — 0. Оцінка інтегруванням підтвердженої швидкості.
 */
class DistanceEstimatorTest {
    private val frameNanos = 120_000_000L
    private val e = DistanceEstimator()
    private var t = 0L

    private fun frames(seconds: Int, motion: Motion, speed: Int, reported: Int = 0) {
        val n = seconds * 1_000_000_000L / frameNanos
        repeat(n.toInt()) {
            t += frameNanos
            e.onFrame(t, motion, speed, reported)
        }
    }

    private fun startSession() {
        frames(3, Motion.COUNTDOWN, 3)
    }

    @Test
    fun `4,0 km per h for 9 min is about 600 m, marked estimated`() {
        startSession()
        frames(9 * 60, Motion.MOVING, 40)
        assertTrue(abs(e.meters - 600) <= 3, "${e.meters}")
        assertTrue(e.estimated)
    }

    @Test
    fun `start speed 0,3 - the pult may legitimately show 0 for the first seconds, no decision yet`() {
        startSession()
        frames(10, Motion.MOVING, 3)
        assertEquals(0, e.meters)
        assertFalse(e.estimated)
        frames(60, Motion.MOVING, 3)
        assertTrue(e.estimated && e.meters in 5..7, "${e.meters}")
    }

    @Test
    fun `braking, idle and countdown add nothing, the value stays as a summary until the next start`() {
        startSession()
        frames(60, Motion.MOVING, 60) // 100 м
        val moved = e.meters
        frames(5, Motion.BRAKING, 30)
        frames(30, Motion.IDLE, 0)
        assertEquals(moved, e.meters, "після стопу — підсумок")
        startSession()
        assertEquals(0, e.meters, "новий старт — з нуля")
        assertFalse(e.estimated)
    }

    @Test
    fun `link outage - the gap is not integrated, counting resumes after`() {
        startSession()
        frames(60, Motion.MOVING, 36) // 1 м/с → 60 м
        val before = e.meters
        t += 30_000_000_000L // 30 с без кадрів
        e.onFrame(t, Motion.MOVING, 36, 0)
        assertEquals(before, e.meters, "30 с обриву не рахуються")
        frames(10, Motion.MOVING, 36)
        assertTrue(e.meters in before + 9..before + 11, "${e.meters}")
    }

    @Test
    fun `pause in moving frames (single idle frame mid-run) does not reset or add`() {
        startSession()
        frames(30, Motion.MOVING, 36)
        val before = e.meters
        t += frameNanos
        e.onFrame(t, Motion.IDLE, 0, 0)
        frames(10, Motion.MOVING, 36)
        assertTrue(e.meters >= before + 9, "одиночний кадр спокою не обнуляє: ${e.meters}")
    }

    @Test
    fun `pult distance appears later - switch to it after a steady second, without going backwards`() {
        startSession()
        frames(60, Motion.MOVING, 36) // ≈ 60 м оцінки
        assertTrue(e.estimated)
        var m = 10
        repeat(DistanceEstimator.TRUST_FRAMES) { t += frameNanos; e.onFrame(t, Motion.MOVING, 36, m) }
        assertFalse(e.estimated, "пульт дає дистанцію ≈ 1 с — віримо")
        val switched = e.meters
        assertTrue(switched >= 60, "без стрибка назад: $switched")
        repeat(20) { t += frameNanos; m++; e.onFrame(t, Motion.MOVING, 36, m) }
        assertEquals(switched + 20, e.meters, "далі — прирости пульта")
    }

    @Test
    fun `single keypad distance spike (1161) neither freezes the estimate nor drops the mark`() {
        startSession()
        frames(36, Motion.MOVING, 10) // 1,0 км/год × 36 с = 10 м — тут 1161 заморожувався
        val before = e.meters
        t += frameNanos
        e.onFrame(t, Motion.MOVING, 10, 1) // одиночне d=1
        frames(60, Motion.MOVING, 40)
        assertTrue(e.estimated)
        assertTrue(e.meters in before + 64..before + 69, "4,0 км/год × 60 с ≈ 67 м далі: ${e.meters}")
        repeat(3) { t += frameNanos; e.onFrame(t, Motion.MOVING, 40, 1) }
        assertTrue(e.estimated, "кілька кадрів сплеску — ще не дані пульта")
    }

    /**
     * Відтворення бігу з логу з частотою пульта (120 мс). [segments] — (секунда від START, швидкість
     * 0,1 км/год) з rx; перші 3 с — відлік; після [stopAt] гальмування −0,1 за кадр.
     *
     * Пульт R804 рахує дистанцію сам, але наш кадр A8 з DIST=0 її обнуляє. Тому в b13/b14 проскакує
     * одиночне `1` приблизно на кожен пройдений метр (видно в 1161 на гальмуванні). Саме ці сплески
     * лічильник сесії 1157 підсумовував (0→1 = +1 м), звідси 0,50 км замість ≈ 0,64 в історії.
     * @return дистанція на секунді [probeAt] (м, «≈») і в кінці.
     */
    private fun replay(segments: List<Pair<Double, Int>>, stopAt: Double, probeAt: Double? = null): Triple<Int, Boolean, Int> {
        var now = 0.0
        var brakeSpeed = -1
        var keypadMeters = 0.0
        var probe: Pair<Int, Boolean>? = null
        while (true) {
            val motion: Motion
            val speed: Int
            when {
                now < 3.0 -> { motion = Motion.COUNTDOWN; speed = 3 }
                now < stopAt -> { motion = Motion.MOVING; speed = (listOf(0.0 to 3) + segments).last { it.first <= now }.second }
                else -> {
                    if (brakeSpeed < 0) brakeSpeed = (listOf(0.0 to 3) + segments).last { it.first <= now }.second
                    if (brakeSpeed > 0) { motion = Motion.BRAKING; speed = brakeSpeed-- } else { motion = Motion.IDLE; speed = 0 }
                }
            }
            val before = keypadMeters.toInt()
            if (motion == Motion.MOVING || motion == Motion.BRAKING) keypadMeters += speed / 36.0 * 0.12
            val reported = if (keypadMeters.toInt() > before) 1 else 0
            e.onFrame((now * 1e9).toLong(), motion, speed, reported)
            if (probeAt != null && probe == null && now >= probeAt) probe = e.meters to e.estimated
            if (motion == Motion.IDLE) break
            now += 0.12
        }
        return Triple(probe?.first ?: e.meters, probe?.second ?: e.estimated, e.meters)
    }

    /** 1161: START 23:33:56.0; 0,3 → 1,0 о 59,56; 4,0 о 34:24,13; Стоп 37:00,97. Фото 0:54 — «0,01» без «≈», історія 0,01. */
    @Test
    fun `replay 1161 - about 0,04 km at 0-54 with the mark, about 180 m at the end`() {
        val (atPhoto, mark, total) = replay(listOf(3.2 to 3, 3.56 to 10, 28.13 to 40), stopAt = 184.97, probeAt = 54.0)
        assertTrue(mark, "на 0:54 — «≈»")
        assertEquals(4, (atPhoto + 5) / 10, "на екрані «≈0,04»: $atPhoto м")
        assertTrue(total in 175..186, "≈ 181 м: $total")
        assertTrue(e.estimated)
    }

    /** 1157, біг 1: START 22:20:11.2; 4,0 з 14,41; кнопкою 4,0 → 3,0 (25,25…28,02); 4,0 з 22:21:08,74; Стоп 22:29:58,51. Історія 0,50. */
    @Test
    fun `replay 1157 run 1 - about 0,64 km instead of 0,50`() {
        val ramp = (0..10).map { 14.05 + it * 0.277 to 40 - it }
        val (_, _, total) = replay(listOf(2.85 to 3, 3.2 to 40) + ramp + listOf(16.8 to 30, 57.54 to 40), stopAt = 587.31)
        assertTrue(total in 625..650, "≈ 637 м: $total")
        assertTrue(e.estimated)
    }

    /** 1157, біг 2: START 22:31:49.4; 4,0 з 52,59; Стоп 22:34:04,37. Історія 0,09. */
    @Test
    fun `replay 1157 run 2 - about 0,15 km instead of 0,09`() {
        val (_, _, total) = replay(listOf(2.8 to 3, 3.19 to 40), stopAt = 134.97)
        assertTrue(total in 142..152, "≈ 147 м: $total")
    }

    @Test
    fun `whole link with a virtual R804 that does not report distance - snapshot gives the estimate`() {
        val sim = Sim(treadmill = VirtualTreadmill(config = VirtualTreadmill.Config(reportsDistance = false)))
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING })
        sim.treadmill.pressSpeedPreset(40)
        sim.run(90_000)
        val s = sim.snapshot()
        assertEquals(0, s.status?.distanceMeters, "пульт — 0")
        assertTrue(s.distanceEstimated)
        assertTrue(s.distanceMeters in 95..102, "4,0 км/год × 90 с ≈ 100 м: ${s.distanceMeters}")
        // Пульт «почав давати» дистанцію — лінк іде за ним, без стрибка назад.
        val before = s.distanceMeters
        sim.treadmill.reportsDistance = true
        sim.run(5_000)
        assertFalse(sim.snapshot().distanceEstimated)
        assertTrue(sim.snapshot().distanceMeters >= before)
        assertEquals(0, sim.stopFramesSent(), "жодного STOP")
    }
}
