package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** R804, programs-export.md, зауваження 6: секунди гальмування мають потрапляти в рядки запису. */
class BrakingSamplesTest {
    private fun t(belt: Belt, speed: Int, sec: Int, dist: Int) =
        Telemetry(LinkStatus.CONNECTED, belt, true, speed, 0, sec, dist, 0, 0, 0)

    @Test
    fun `the last sample matches the summary when the belt brakes for several seconds`() {
        val r = SessionRecorder { 0L }
        r.onTelemetry(t(Belt.IDLE, 0, 0, 0))
        for (s in 1..100) r.onTelemetry(t(Belt.MOVING, 50, s, s * 50 / 36))
        for (s in 101..105) r.onTelemetry(t(Belt.BRAKING, 50 - (s - 100) * 10, s, 138 + (s - 100)))
        val summary = assertNotNull(r.onTelemetry(t(Belt.IDLE, 0, 0, 0)))
        assertEquals(105, summary.durationSeconds)
        assertEquals(summary.durationSeconds, summary.samples.last().second)
        assertEquals(summary.distanceMeters, summary.samples.last().distanceMeters)
    }
}
