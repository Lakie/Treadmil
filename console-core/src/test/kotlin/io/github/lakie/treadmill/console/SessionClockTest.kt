package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Годинник R804 без батарейки RTC (docs/dev/clock.md): 2011 рік до часу з мережі. */
class SessionClockTest {
    private val r804Boot = 1_293_890_400_000L
    private val dec2026 = 1_798_000_000_000L

    private fun t(belt: Belt, sec: Int, speed: Int = 60) = Telemetry(LinkStatus.CONNECTED, belt, true, speed, 0, sec, sec * 60 / 36, 0, sec / 10, 0)

    private class Clocks(var wall: Long, var mono: Long = 50_000)

    private fun run(c: Clocks, seconds: Int, onSecond: (Int) -> Unit = {}): WorkoutSummary {
        val rec = SessionRecorder({ c.mono }, { c.wall })
        for (s in 0..seconds) {
            onSecond(s)
            rec.onTelemetry(t(Belt.MOVING, s))
            c.mono += 1_000
            c.wall += 1_000
        }
        return assertNotNull(rec.onTelemetry(t(Belt.IDLE, seconds, 0)))
    }

    @Test
    fun `valid clock - start as before`() {
        val s = run(Clocks(dec2026), 600)
        assertTrue(s.timeKnown)
        assertEquals(dec2026, s.startedAtMillis)
        assertEquals(50_000, s.startedMonoMillis)
    }

    @Test
    fun `clock synced in the middle - start recomputed from monotonic time`() {
        val c = Clocks(r804Boot)
        val s = run(c, 600) { if (it == 300) c.wall = dec2026 }
        assertTrue(s.timeKnown)
        assertEquals(dec2026 - 300_000, s.startedAtMillis)
    }

    @Test
    fun `never synced - saved with unknown time and monotonic start`() {
        val s = run(Clocks(r804Boot), 600)
        assertFalse(s.timeKnown)
        assertEquals(r804Boot, s.startedAtMillis)
        assertEquals(50_000, s.startedMonoMillis)
        assertTrue(s.worthSaving)
    }
}
