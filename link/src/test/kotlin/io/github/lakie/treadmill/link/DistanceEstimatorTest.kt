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
    fun `pult distance appears later - switch to it without going backwards`() {
        startSession()
        frames(60, Motion.MOVING, 36) // ≈ 60 м оцінки
        val est = e.meters
        assertTrue(e.estimated)
        e.onFrame(t + frameNanos, Motion.MOVING, 36, 10) // пульт почав з 10 м
        t += frameNanos
        assertFalse(e.estimated)
        assertTrue(e.meters >= est, "без стрибка назад")
        e.onFrame(t + frameNanos, Motion.MOVING, 36, 30)
        t += frameNanos
        assertEquals(est + 20, e.meters, "далі — прирости пульта")
    }

    @Test
    fun `pult that reports distance from the start is used as is, never estimated`() {
        startSession()
        var m = 0
        repeat(500) {
            t += frameNanos
            if (it % 8 == 0) m++
            e.onFrame(t, Motion.MOVING, 30, m)
        }
        assertEquals(m, e.meters)
        assertFalse(e.estimated)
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
