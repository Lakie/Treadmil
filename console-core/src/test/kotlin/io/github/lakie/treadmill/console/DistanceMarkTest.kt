package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** «≈» усюди, де показується дистанція, яку рахує планшет (R804, збірка 1161). */
class DistanceMarkTest {
    private fun t(meters: Int, estimated: Boolean, belt: Belt = Belt.MOVING, sec: Int = 54) =
        Telemetry(LinkStatus.CONNECTED, belt, speedTenthsKmh = 40, elapsedSeconds = sec, distanceMeters = meters, distanceEstimated = estimated)

    @Test
    fun `format adds the mark only for estimates`() {
        assertEquals("≈0,04", Format.distanceKm(36, true))
        assertEquals("0,04", Format.distanceKm(36, false))
    }

    @Test
    fun `thin panel shows the mark`() {
        assertEquals("≈0,04", PanelLogic.model(t(36, true)).distance)
        assertEquals("0,04", PanelLogic.model(t(36, false)).distance)
    }

    @Test
    fun `summary remembers that the distance was estimated`() {
        val r = SessionRecorder { 0L }
        for (s in 0..120) r.onTelemetry(t(s, true, sec = s))
        val summary = r.onTelemetry(t(120, true, Belt.IDLE, 120))!!
        assertTrue(summary.distanceEstimated)
        assertEquals(120, summary.distanceMeters)
    }
}

/** Підсумок із логів 1157/1161: середня = дистанція / час; «під питанням» — лише явно хибні. */
class DistanceQuestionableTest {
    private fun summary(seconds: Int, meters: Int, speed: Int) = WorkoutSummary(
        startedAtMillis = 0, durationSeconds = seconds, distanceMeters = meters, caloriesKcal = 0,
        avgSpeedTenthsKmh = 0, avgHeartRateBpm = null, maxHeartRateBpm = null, elevationGainMeters = 0,
        zoneSeconds = listOf(0, 0, 0, 0, 0), samples = (0 until seconds).map { Sample(it, speed, 0, 0) }, endedByKey = false,
    )

    @Test
    fun `history records of 1161 and 1157 vs the fixed values`() {
        assertTrue(summary(186, 10, 40).distanceQuestionable, "1161: 03:06 · 0,01 км на 4,0")
        assertEquals(false, summary(186, 181, 40).distanceQuestionable, "1161 з оцінкою")
        assertEquals(false, summary(587, 500, 40).distanceQuestionable, "1157: 0,50 — занижено, але правдоподібно")
        assertEquals(false, summary(137, 90, 40).distanceQuestionable, "1157: 0,09")
        assertEquals(false, summary(0, 0, 0).distanceQuestionable)
    }

    @Test
    fun `average speed is distance over moving time, from the estimate`() {
        val r = SessionRecorder { 0L }
        // 4,0 км/год × 181 с ≈ 201 м з оцінки, пульт дає 0.
        for (s in 0..181) r.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = 40, elapsedSeconds = s, distanceMeters = s * 10 / 9, distanceEstimated = true))
        val sum = r.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE, elapsedSeconds = 181, distanceMeters = 201, distanceEstimated = true))!!
        assertEquals(201, sum.distanceMeters)
        assertEquals(40, sum.avgSpeedTenthsKmh)
        assertEquals(false, sum.distanceQuestionable)
    }
}
