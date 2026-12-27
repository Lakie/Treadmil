package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals

class ConsoleEventsTest {
    private fun frame(belt: Belt, s: Int = 0, link: LinkStatus = LinkStatus.CONNECTED, key: Boolean = false, event: Int = 0, dist: Int = s * 2) =
        Telemetry(link, belt, speedTenthsKmh = if (belt == Belt.MOVING) 50 else 0, elapsedSeconds = s, distanceMeters = dist, keyRemovedSinceIdle = key, eventCode = event)

    @Test
    fun workoutStartAndEndOncePerSession() {
        val rec = SessionRecorder { 1_000_000 }
        val det = ConsoleEventDetector()
        val events = ArrayList<ConsoleEvent>()
        val frames = listOf(frame(Belt.IDLE)) + (0..70).map { frame(Belt.MOVING, it) } + frame(Belt.BRAKING, 70) + frame(Belt.IDLE) + frame(Belt.IDLE)
        for (f in frames) {
            rec.onTelemetry(f)
            events += det.onFrame(f, rec.isActive)
        }
        assertEquals(listOf(ConsoleEvent.WORKOUT_STARTED, ConsoleEvent.WORKOUT_ENDED), events)
    }

    @Test
    fun keyRemovedOnceUntilCleared() {
        val det = ConsoleEventDetector()
        assertEquals(listOf(ConsoleEvent.KEY_REMOVED), det.onFrame(frame(Belt.IDLE, event = Telemetry.EVENT_KEY_REMOVED), false))
        assertEquals(emptyList(), det.onFrame(frame(Belt.IDLE, key = true), false))
        assertEquals(emptyList(), det.onFrame(frame(Belt.IDLE, key = true, event = Telemetry.EVENT_KEY_REMOVED), false))
        assertEquals(emptyList(), det.onFrame(frame(Belt.IDLE), false))
        assertEquals(listOf(ConsoleEvent.KEY_REMOVED), det.onFrame(frame(Belt.IDLE, key = true), false))
    }

    @Test
    fun linkLostOnlyAfterLinkWasSeen() {
        val det = ConsoleEventDetector()
        assertEquals(emptyList(), det.onFrame(Telemetry.UNKNOWN, false), "старт консолі без зв'язку — не подія")
        assertEquals(emptyList(), det.onFrame(frame(Belt.IDLE, link = LinkStatus.STALE), false))
        assertEquals(listOf(ConsoleEvent.LINK_LOST), det.onFrame(frame(Belt.IDLE, link = LinkStatus.LOST), false))
        assertEquals(emptyList(), det.onFrame(Telemetry.UNKNOWN, false))
        assertEquals(emptyList(), det.onFrame(frame(Belt.IDLE), false))
        assertEquals(listOf(ConsoleEvent.LINK_LOST), det.onFrame(Telemetry.UNKNOWN, false))
    }

    @Test
    fun samplesCarryTreadmillDistance() {
        val rec = SessionRecorder { 1_000_000 }
        (0..3).forEach { rec.onTelemetry(frame(Belt.MOVING, it, dist = it * 3)) }
        assertEquals(listOf(0, 3, 6, 9), rec.currentSamples().map { it.distanceMeters })
    }
}
