package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionAndScreenTest {
    private fun t(belt: Belt, speed: Int = 0, sec: Int = 0, dist: Int = 0, kcal: Int = 0, event: Int = 0, hr: Int = 0, incline: Int = 0, key: Boolean = false, link: LinkStatus = LinkStatus.CONNECTED) =
        Telemetry(link, belt, true, speed, incline, sec, dist, hr, kcal, event, keyRemovedSinceIdle = key)

    /** Тренування 5 хв на 6,0 км/год з нахилом 3 %, далі стоп, гальмування й нулі. */
    private fun run(recorder: SessionRecorder, machine: ScreenMachine, seconds: Int = 300): WorkoutSummary? {
        var summary: WorkoutSummary? = null
        fun feed(x: Telemetry) {
            val s = recorder.onTelemetry(x, maxHeartRate = 190)
            if (s != null) summary = s
            machine.onTelemetry(x, s)
        }
        feed(t(Belt.IDLE))
        feed(t(Belt.COUNTDOWN, speed = 3, event = Telemetry.EVENT_START))
        feed(t(Belt.COUNTDOWN, speed = 2))
        for (s in 1..seconds) feed(t(Belt.MOVING, 60, s, s * 60 / 36, kcal = s / 10, hr = if (s > 10) 140 else 0, incline = 3))
        feed(t(Belt.BRAKING, 60, seconds, seconds * 60 / 36, kcal = 0, event = Telemetry.EVENT_BRAKING))
        feed(t(Belt.BRAKING, 30, seconds, seconds * 60 / 36, kcal = 0))
        feed(t(Belt.IDLE, 0, 0, 0, event = Telemetry.EVENT_STOP))
        return summary
    }

    @Test
    fun `session summary keeps calories frozen before the keypad resets them`() {
        val machine = ScreenMachine()
        val s = assertNotNull(run(SessionRecorder { 1_000_000L }, machine))
        assertEquals(300, s.durationSeconds)
        assertEquals(500, s.distanceMeters)
        assertEquals(30, s.caloriesKcal)
        assertEquals(60, s.avgSpeedTenthsKmh)
        assertEquals(140, s.avgHeartRateBpm)
        assertTrue(s.elevationGainMeters in 14..15, "500 м × 3 % ≈ 15 м: ${s.elevationGainMeters}")
        assertEquals(290, s.zoneSeconds[2], "140/190 = 73 % — зона 3")
        assertTrue(s.worthSaving)
        assertEquals(Layer.SUMMARY, machine.screen().layer)
        assertEquals(s, machine.screen().summary)
    }

    @Test
    fun `short sessions are not saved, guests never`() {
        val s = assertNotNull(run(SessionRecorder(), ScreenMachine(), seconds = 30))
        assertEquals(false, s.worthSaving)
        val long = assertNotNull(run(SessionRecorder(), ScreenMachine()))
        assertEquals(false, HistoryPolicy.shouldSave(Profile.GUEST, long))
        assertEquals(true, HistoryPolicy.shouldSave(Profile(1, "Олег"), long))
    }

    @Test
    fun `screens follow the belt - countdown, workout page, braking, summary closed by a second physical stop`() {
        val m = ScreenMachine()
        m.onTelemetry(t(Belt.IDLE))
        assertEquals(Layer.NONE, m.screen().layer)
        assertEquals(Page.HOME, m.screen().page)
        m.onTelemetry(t(Belt.COUNTDOWN, 3, event = 1))
        assertEquals(Layer.COUNTDOWN, m.screen().layer)
        m.onTelemetry(t(Belt.MOVING, 3, 1))
        assertEquals(Page.WORKOUT, m.screen().page)
        assertEquals(Layer.NONE, m.screen().layer)
        m.onTelemetry(t(Belt.MOVING, 80, 2))
        m.onTelemetry(t(Belt.BRAKING, 80, 3, event = Telemetry.EVENT_BRAKING))
        assertEquals(Layer.BRAKING, m.screen().layer)
        assertEquals(80, m.screen().brakingFromTenthsKmh)
        val summary = WorkoutSummary(0, 120, 300, 10, 50, null, null, 0, List(5) { 0 }, emptyList(), false)
        m.onTelemetry(t(Belt.IDLE, event = Telemetry.EVENT_STOP), summary)
        assertEquals(Layer.SUMMARY, m.screen().layer)
        repeat(3) { m.onTelemetry(t(Belt.IDLE, event = Telemetry.EVENT_STOP)) } // хвіст 02 від самого стопу
        repeat(10) { m.onTelemetry(t(Belt.IDLE)) }
        assertEquals(Layer.SUMMARY, m.screen().layer)
        m.onTelemetry(t(Belt.IDLE, event = Telemetry.EVENT_STOP)) // друге ■ на панелі
        assertEquals(Layer.NONE, m.screen().layer)
        assertEquals(Page.HOME, m.screen().page)
    }

    @Test
    fun `key removed covers everything in any state until key in place`() {
        val m = ScreenMachine()
        m.onTelemetry(t(Belt.MOVING, 60, 100))
        m.navigate(Page.MEDIA)
        m.onTelemetry(t(Belt.IDLE, event = Telemetry.EVENT_KEY_REMOVED, key = true))
        assertEquals(Layer.KEY_OUT, m.screen().layer)
        m.onTelemetry(t(Belt.IDLE, key = true))
        assertEquals(Layer.KEY_OUT, m.screen().layer)
        m.keyInPlace()
        assertEquals(Layer.NONE, m.screen().layer)
        assertEquals(Page.HOME, m.screen().page)
    }

    @Test
    fun `no link - full screen outside a workout, banner during it`() {
        val m = ScreenMachine()
        m.onTelemetry(t(Belt.IDLE, link = LinkStatus.LOST))
        assertEquals(Layer.NO_LINK, m.screen().layer)
        m.onTelemetry(t(Belt.MOVING, 60, 10))
        m.onTelemetry(t(Belt.MOVING, 60, 11, link = LinkStatus.STALE))
        assertEquals(Layer.NONE, m.screen().layer)
        assertTrue(m.screen().staleBanner)
        m.onTelemetry(Telemetry.UNKNOWN)
        assertEquals(Layer.NONE, m.screen().layer, "посеред тренування метрики не перекриваємо")
        assertTrue(m.screen().staleBanner)
    }

    @Test
    fun `external start banner during the countdown`() {
        val m = ScreenMachine()
        m.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN, speedTenthsKmh = 3, automaticSource = "com.kinomap"))
        assertEquals("com.kinomap", m.screen().externalStartBy)
        m.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN, speedTenthsKmh = 2, automaticSource = "program"))
        assertNull(m.screen().externalStartBy)
    }

    @Test
    fun `last selected profile on start, guest only if none or chosen`() {
        val store = MemoryProfileStore()
        val pm = ProfileManager(store)
        assertTrue(pm.current().isGuest)
        val a = pm.save(Profile(0, "Олег", maxSpeedTenthsKmh = 120))
        val b = pm.save(Profile(0, "Юля", age = 30))
        assertEquals(a, pm.current().id, "нічого не вибрано — перший")
        pm.select(b)
        assertEquals(b, ProfileManager(store).current().id, "після перезапуску — останній вибраний")
        assertEquals(187, pm.current().maxHeartRate)
        pm.select(Profile.GUEST_ID)
        assertTrue(pm.current().isGuest)
        pm.select(a)
        assertEquals(ProfileLimits(120, null), pm.limits())
        pm.delete(a)
        assertEquals(b, pm.current().id)
    }

    @Test
    fun `panel - Stop becomes Start without a workout, countdown digit, braking text`() {
        // Інші тести могли щойно показати рух: «Старт» — лише після 2 с спокою.
        PanelLogic.model(t(Belt.IDLE))
        Thread.sleep(PanelLogic.START_AFTER_IDLE_MS + 50)
        assertEquals(PanelPrimary.START, PanelLogic.model(t(Belt.IDLE)).primary)
        assertEquals(PanelPrimary.STOP, PanelLogic.model(t(Belt.MOVING, 60)).primary)
        assertEquals(3, PanelLogic.model(t(Belt.COUNTDOWN, 3)).countdownDigit)
        assertEquals("Зупиняємось… 4,1 км/год · тримайтеся за поручні", PanelLogic.model(t(Belt.BRAKING, 41)).brakingText)
        val stale = PanelLogic.model(t(Belt.MOVING, 60, link = LinkStatus.STALE))
        assertEquals(PanelPrimary.STOP, stale.primary)
        assertTrue(stale.staleBanner)
        assertEquals(false, stale.controlsEnabled)
    }

    @Test
    fun `identical idle frames do not redraw the screen, a change or two seconds do`() {
        var now = 0L
        val gate = RenderGate { now }
        val m = ScreenMachine()
        val idle = Telemetry(LinkStatus.CONNECTED, Belt.IDLE)
        assertTrue(gate.shouldRender(idle, m.screen()))
        repeat(9) {
            now += 200
            assertEquals(false, gate.shouldRender(idle, m.screen()), "той самий кадр через ${now} мс")
        }
        now += 200
        assertTrue(gate.shouldRender(idle, m.screen()), "раз на 2 с — для діагностики")
        now += 200
        assertTrue(gate.shouldRender(idle.copy(keyRemovedSinceIdle = true), m.screen()))
        now += 200
        m.navigate(Page.SETTINGS)
        assertTrue(gate.shouldRender(idle.copy(keyRemovedSinceIdle = true), m.screen()))
        assertTrue(gate.shouldRender(idle.copy(keyRemovedSinceIdle = true), m.screen(), force = true))
    }
}
