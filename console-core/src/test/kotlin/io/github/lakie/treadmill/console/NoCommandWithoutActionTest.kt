package io.github.lakie.treadmill.console

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Логіка консолі не шле команд сама: кадри стану доріжки, навігація, закриття підсумку,
 * «Ключ на місці», запис сесії — нуль команд. Кожна дія людини — рівно одна команда.
 * STOP у порту відсутній за типом (`TreadmillPort` його не має) — він можливий лише з
 * `ConsoleRuntime.stop(HumanTap)` в `:app`, що перевіряє `UiStopCallSitesTest`.
 */
class NoCommandWithoutActionTest {
    private class RecordingPort : TreadmillPort {
        val calls = ArrayList<String>()
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0.also { calls += "start" }
        override fun setSpeed(speedTenthsKmh: Int): Int = 0.also { calls += "speed:$speedTenthsKmh" }
        override fun setIncline(inclinePercent: Int): Int = 0.also { calls += "incline:$inclinePercent" }
    }

    private fun randomTelemetry(r: Random) = Telemetry(
        LinkStatus.entries.random(r), Belt.entries.random(r), r.nextBoolean(), r.nextInt(0, 200), r.nextInt(0, 15),
        r.nextInt(0, 4000), r.nextInt(0, 9000), r.nextInt(0, 190), r.nextInt(0, 300),
        listOf(0, 1, 2, 5, 0x63).random(r), automaticSource = listOf(null, "program", "com.kinomap").random(r),
        keyRemovedSinceIdle = r.nextBoolean(),
    )

    @Test
    fun `state frames, navigation and screen events produce no command at all`() {
        repeat(50) { seed ->
            val r = Random(seed)
            val port = RecordingPort()
            val c = ConsoleController(port)
            val m = ScreenMachine()
            val rec = SessionRecorder()
            val profiles = ProfileManager(MemoryProfileStore())
            repeat(500) {
                val t = randomTelemetry(r)
                c.onTelemetry(t)
                m.onTelemetry(t, rec.onTelemetry(t, profiles.current().maxHeartRate))
                PanelLogic.model(t)
                when (r.nextInt(4)) {
                    0 -> m.navigate(Page.entries.random(r))
                    1 -> m.dismissSummary()
                    2 -> m.keyInPlace()
                    else -> profiles.select(Profile.GUEST_ID)
                }
            }
            assertEquals(emptyList(), port.calls, "сценарій $seed")
        }
    }

    @Test
    fun `every human action sends exactly one command`() {
        repeat(20) { seed ->
            val r = Random(seed)
            val port = RecordingPort()
            val c = ConsoleController(port)
            var actions = 0
            repeat(300) {
                c.onTelemetry(randomTelemetry(r))
                if (r.nextInt(3) == 0) {
                    actions++
                    when (r.nextInt(6)) {
                        0 -> if (c.start(QuickStart.DEFAULTS.random(r)) == ConsoleController.RESULT_NOT_IDLE) actions--
                        1 -> c.speedStep(if (r.nextBoolean()) 1 else -1)
                        2 -> c.speedPreset(ConsoleController.SPEED_PRESETS.random(r))
                        3 -> c.inclinePreset(ConsoleController.INCLINE_PRESETS.random(r))
                        4 -> c.inclineZero()
                        else -> c.inclineStep(1)
                    }
                }
            }
            assertEquals(actions, port.calls.size)
            assertTrue(port.calls.none { it.contains(":-") }, "від'ємних значень немає")
        }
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

    @Test
    fun `start right after the belt stopped is refused without a command, later it goes`() {
        var now = 0L
        val port = RecordingPort()
        val c = ConsoleController(port) { now }
        c.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.BRAKING, speedTenthsKmh = 10))
        now += 500
        c.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
        assertEquals(ConsoleController.RESULT_NOT_IDLE, c.start())
        assertEquals(emptyList(), port.calls)
        now += ConsoleController.START_AFTER_IDLE_MS
        c.start()
        assertEquals(listOf("start"), port.calls)
    }

    @Test
    fun `the panel shows Start only after two seconds of rest`() {
        var now = 0L
        PanelLogic.clock = { now }
        try {
            PanelLogic.model(Telemetry(LinkStatus.CONNECTED, Belt.BRAKING, speedTenthsKmh = 10))
            now += 1_000
            assertEquals(PanelPrimary.STOP, PanelLogic.model(Telemetry(LinkStatus.CONNECTED, Belt.IDLE)).primary)
            now += 1_500
            assertEquals(PanelPrimary.START, PanelLogic.model(Telemetry(LinkStatus.CONNECTED, Belt.IDLE)).primary)
        } finally {
            PanelLogic.clock = { System.nanoTime() / 1_000_000 }
        }
    }

    @Test
    fun `the companion stream window hides behind every state layer`() {
        assertTrue(StreamVisibility.show(CompanionUi.STREAMING, layerShown = false, overlayDenied = false, pageVisible = true))
        assertEquals(false, StreamVisibility.show(CompanionUi.STREAMING, layerShown = true, overlayDenied = false, pageVisible = true))
        assertEquals(false, StreamVisibility.show(CompanionUi.STREAMING, layerShown = false, overlayDenied = false, pageVisible = false))
        assertEquals(false, StreamVisibility.show(CompanionUi.NO_SIGNAL, layerShown = false, overlayDenied = false, pageVisible = true))
        assertEquals(false, StreamVisibility.show(CompanionUi.STREAMING, layerShown = false, overlayDenied = true, pageVisible = true))
        // Кожен шар стану (зокрема «Ключ вийнято» і підсумок після стопу) ховає стрім.
        val m = ScreenMachine()
        m.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = 60, elapsedSeconds = 100))
        m.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE, eventCode = Telemetry.EVENT_KEY_REMOVED, keyRemovedSinceIdle = true))
        assertEquals(Layer.KEY_OUT, m.screen().layer)
        assertEquals(false, StreamVisibility.show(CompanionUi.STREAMING, m.screen().layer != Layer.NONE, false, true))
        assertTrue(StreamVisibility.boundsChanged(null, intArrayOf(1, 2, 3, 4)))
        assertEquals(false, StreamVisibility.boundsChanged(intArrayOf(1, 2, 3, 4), intArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun `current profile is cached and refreshed by changes`() {
        var reads = 0
        val store = object : ProfileStore by MemoryProfileStore() {}
        val counting = object : ProfileStore by store {
            override fun all(): List<Profile> = store.all().also { reads++ }
        }
        val pm = ProfileManager(counting)
        val id = pm.save(Profile(0, "Олег"))
        repeat(100) { pm.current() }
        assertEquals(1, reads, "без SQLite на кожен кадр")
        pm.save(Profile(id, "Олег Б."))
        assertEquals("Олег Б.", pm.current().name)
    }

    @Test
    fun `every refused or ignored start has a human-readable reason`() {
        assertTrue(StartFeedback.blocker(Telemetry(LinkStatus.LOST, Belt.UNKNOWN))!!.contains("зв'язку"))
        assertTrue(StartFeedback.blocker(Telemetry(LinkStatus.STALE, Belt.IDLE))!!.contains("зв'язку"))
        assertEquals("Полотно ще рухається", StartFeedback.blocker(Telemetry(LinkStatus.CONNECTED, Belt.BRAKING)))
        assertEquals(null, StartFeedback.blocker(Telemetry(LinkStatus.CONNECTED, Belt.IDLE)))
        val keyOut = Telemetry(LinkStatus.CONNECTED, Belt.IDLE, keyRemovedSinceIdle = true)
        assertTrue(StartFeedback.noMotion(keyOut)!!.contains("вставте ключ"))
        assertTrue(StartFeedback.noMotion(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))!!.contains("ключ"))
        assertEquals(null, StartFeedback.noMotion(Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN)))
    }
}
