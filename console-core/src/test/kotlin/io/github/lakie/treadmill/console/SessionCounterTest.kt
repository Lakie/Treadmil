package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals

/** BUG-25: лічильники доріжки переповнюються (256 хв, 25 600 м) — сесія рахує сама. */
class SessionCounterTest {
    private fun moving(raw: Int, dist: Int) = Telemetry(LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = 40, elapsedSeconds = raw, distanceMeters = dist)

    @Test
    fun sessionLongerThanTreadmillCountersKeepsMonotonicSecondsAndDistance() {
        val rec = SessionRecorder { 100_000_000 }
        val total = 17_160
        for (sec in 0 until total) rec.onTelemetry(moving(sec % 15_360, (sec * 2) % 25_600))
        val samples = rec.currentSamples()
        assertEquals(total, samples.size)
        assertEquals((0 until total).toList(), samples.map { it.second })
        assertEquals((0 until total).map { it * 2 }, samples.map { it.distanceMeters })
        val s = rec.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE, elapsedSeconds = 0, distanceMeters = 0))!!
        assertEquals(total - 1, s.durationSeconds)
        assertEquals((total - 1) * 2, s.distanceMeters)
        assertEquals(total, s.samples.map { it.second }.distinct().size)
    }

    @Test
    fun resetAfterStopDoesNotShrinkOrJump() {
        val c = SessionCounter(15_360, 60)
        c.start(600) // консоль приєдналась посеред бігу
        assertEquals(610, c.step(610))
        assertEquals(610, c.step(0)) // скидання після стопу — не переповнення
        assertEquals(613, c.step(3))
        assertEquals(613, c.step(-1))
    }

    @Test
    fun wrapOnlyWhenPlausible() {
        val c = SessionCounter(15_360, 60)
        c.start(15_350)
        assertEquals(15_365, c.step(5)) // 15 350 → 5: +15 с через модуль
        val d = SessionCounter(15_360, 60)
        d.start(10_000)
        assertEquals(10_000, d.step(5)) // не біля межі: скидання
    }
}
