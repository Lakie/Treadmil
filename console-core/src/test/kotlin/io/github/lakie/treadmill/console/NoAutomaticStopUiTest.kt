package io.github.lakie.treadmill.console

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Інваріант UI (Р1): STOP іде лише з кнопок «Стоп» / «Скасувати». Закриття екрана, HOME, перехід
 * у чужий застосунок, оновлення, зміни стану доріжки, навігація — нічого не шлють.
 */
class NoAutomaticStopUiTest {
    private class RecordingPort : TreadmillPort {
        val calls = ArrayList<String>()
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0.also { calls += "start" }
        override fun stop(): Int = 0.also { calls += "stop" }
        override fun setSpeed(speedTenthsKmh: Int): Int = 0.also { calls += "speed:$speedTenthsKmh" }
        override fun setIncline(inclinePercent: Int): Int = 0.also { calls += "incline:$inclinePercent" }
    }

    @Test
    fun `nothing but an explicit stop sends STOP`() {
        repeat(50) { seed ->
            val r = Random(seed)
            val port = RecordingPort()
            val c = ConsoleController(port)
            val m = ScreenMachine()
            val rec = SessionRecorder()
            repeat(300) {
                val t = Telemetry(
                    LinkStatus.entries.random(r), Belt.entries.random(r), r.nextBoolean(), r.nextInt(0, 200), r.nextInt(0, 15),
                    r.nextInt(0, 4000), r.nextInt(0, 9000), r.nextInt(0, 190), r.nextInt(0, 300),
                    listOf(0, 1, 2, 5, 0x63).random(r), keyRemovedSinceIdle = r.nextBoolean(),
                )
                c.onTelemetry(t)
                m.onTelemetry(t, rec.onTelemetry(t))
                when (r.nextInt(12)) {
                    0 -> c.start(QuickStart.DEFAULTS.random(r))
                    1 -> c.speedStep(if (r.nextBoolean()) 1 else -1)
                    2 -> c.speedPreset(ConsoleController.SPEED_PRESETS.random(r))
                    3 -> c.inclinePreset(ConsoleController.INCLINE_PRESETS.random(r))
                    4 -> c.inclineZero()
                    5 -> c.onScreenHidden()
                    6 -> c.onHomePressed()
                    7 -> c.onExternalAppOpened()
                    8 -> c.onUpdateStarting()
                    9 -> m.navigate(Page.entries.random(r))
                    10 -> if (r.nextBoolean()) m.dismissSummary() else m.keyInPlace()
                    else -> c.onClosed()
                }
            }
            assertEquals(0, port.calls.count { it == "stop" }, "сценарій $seed")
            assertTrue(port.calls.isNotEmpty())
        }
    }

    @Test
    fun `stop and cancel buttons send exactly one STOP each`() {
        val port = RecordingPort()
        val c = ConsoleController(port)
        c.stop()
        assertEquals(listOf("stop"), port.calls)
    }

    @Test
    fun `quick taps on plus build on the last requested speed`() {
        var now = 0L
        val port = RecordingPort()
        val c = ConsoleController(port) { now }
        c.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = 60))
        c.speedStep(1)
        c.speedStep(1)
        assertEquals(listOf("speed:61", "speed:62"), port.calls)
        now += 5_000
        c.speedStep(1)
        assertEquals("speed:61", port.calls.last(), "через 2 с — від того, що показує доріжка")
    }
}
