package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.ScreenMachine
import io.github.lakie.treadmill.console.SessionRecorder
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.route.RouteFixtures.hill
import io.github.lakie.treadmill.console.route.RouteFixtures.profile
import io.github.lakie.treadmill.console.route.RouteFixtures.track
import io.github.lakie.treadmill.control.Caller
import io.github.lakie.treadmill.control.ClientRole
import io.github.lakie.treadmill.control.ControlCore
import io.github.lakie.treadmill.control.MemoryGrantStore
import io.github.lakie.treadmill.control.ResultCode
import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.Connection
import io.github.lakie.treadmill.link.ControlSource
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.TreadmillLink
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.TreadmillLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Маршрут з реальним ядром керування (`ControlCore`, арбітр з осями, лінк) і віртуальною доріжкою:
 * людина керує швидкістю (екран і клавіатура) — маршрут не стає на паузу; нахил слідує за рельєфом;
 * ручний нахил — пауза до «Продовжити»; кінець маршруту — без STOP і без жодної команди швидкості
 * від токена PROGRAM.
 */
class RouteIntegrationTest {
    private val ours = setOf("aa11")
    private val app = Caller(10_001, "io.github.lakie.treadmill", ours)

    private inner class Rig(route: RouteProfile, var limits: ProfileLimits = ProfileLimits(null, null)) {
        var nowMs = 0L
        val now get() = nowMs * 1_000_000L
        val core = ControlCore(ours, MemoryGrantStore(), clock = { nowMs })
        val link: TreadmillLink = core.newLink().also { core.attach(it) }
        val treadmill = VirtualTreadmill()
        val sent = ArrayList<CommandFrame>()
        val programCommands = ArrayList<String>()
        private var nextTx = 0L
        private var nextUi = 0L
        val recorder = SessionRecorder { nowMs }
        val uiToken = core.requestControl(app, ClientRole.UI, "ui").token
        private var programToken = 0L
        val engine = RouteEngine(
            object : RouteInclinePort {
                override fun setIncline(inclinePercent: Int): Int {
                    if (programToken <= 0) programToken = core.requestControl(app, ClientRole.PROGRAM, "program").token
                    programCommands += "incline:$inclinePercent"
                    return core.setIncline(app, programToken, inclinePercent)
                }

                override fun release() {
                    if (programToken > 0) core.releaseControl(app, programToken)
                    programToken = 0
                }
            },
            { limits },
            { nowMs },
        )
        val route = route

        fun run(ms: Long) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs++
                treadmill.drain(now) { link.onBytes(byteArrayOf(it.value), 0, 1, it.atNanos) }
                if (nowMs >= nextTx) {
                    nextTx += 200
                    link.nextTxFrame(now)?.let { bytes ->
                        sent += requireNotNull(CommandFrame.decode(bytes))
                        treadmill.receive(bytes)
                    }
                }
                if (nowMs >= nextUi) {
                    nextUi += 250
                    val t = telemetry()
                    recorder.onTelemetry(t)
                    engine.onTelemetry(t, recorder.distanceMeters)
                }
            }
        }

        fun runUntil(maxMs: Long, cond: () -> Boolean): Boolean {
            val end = nowMs + maxMs
            while (nowMs < end) {
                run(50)
                if (cond()) return true
            }
            return false
        }

        fun telemetry(): Telemetry {
            val s = link.snapshot(now)
            val st = s.status
            return Telemetry(
                link = when (s.connection) {
                    Connection.CONNECTED -> LinkStatus.CONNECTED
                    Connection.STALE -> LinkStatus.STALE
                    Connection.LOST -> LinkStatus.LOST
                },
                belt = when (s.motion) {
                    Motion.IDLE -> Belt.IDLE
                    Motion.COUNTDOWN -> Belt.COUNTDOWN
                    Motion.MOVING -> Belt.MOVING
                    Motion.BRAKING -> Belt.BRAKING
                    Motion.UNKNOWN -> Belt.UNKNOWN
                },
                hasStatus = st != null,
                speedTenthsKmh = st?.speedTenthsKmh ?: 0,
                inclinePercent = st?.inclinePercent ?: 0,
                elapsedSeconds = st?.elapsedSeconds ?: 0,
                distanceMeters = st?.distanceMeters ?: 0,
                eventCode = st?.eventCode ?: 0,
                automaticSource = when (val a = s.automaticSource) {
                    ControlSource.Program -> ScreenMachine.PROGRAM
                    is ControlSource.External -> a.packageName
                    else -> null
                },
                automaticPaused = s.automaticPaused,
            )
        }

        /** Людина: «Почати маршрут», потім звичайний «Старт» з екрана і швидкість 10 км/год. */
        fun humanStarts(speed: Int = 100) {
            run(1_500)
            assertEquals(ResultCode.OK, engine.begin("route:test", "Тест", route))
            assertEquals(RoutePhase.ARMED, engine.status.phase)
            assertEquals(ResultCode.OK, core.start(app, uiToken, speed, 0))
            assertTrue(runUntil(15_000) { engine.status.phase == RoutePhase.RUNNING && treadmill.speedTenthsKmh == speed }, "${engine.status}")
        }

        fun humanResume() {
            assertEquals(ResultCode.OK, core.resume(app, uiToken))
            engine.resume()
        }

        fun stops() = sent.count { it.command == CommandCode.STOP }
    }

    private val climb = profile(track(2_000.0, elevation = hill(6.0, upM = 600.0, total = 2_000.0)))

    @Test
    fun `incline follows the terrain while the human drives the speed, end of route without STOP`() {
        val rig = Rig(climb)
        rig.humanStarts()
        assertTrue(rig.runUntil(240_000) { rig.treadmill.inclinePercent == 6 }, "нахил підйому: ${rig.treadmill.inclinePercent}, ${rig.engine.status}")
        // Людина міняє швидкість — з екрана і кнопками клавіатури: маршрут не на паузі.
        assertEquals(ResultCode.OK, rig.core.setSpeed(app, rig.uiToken, 80))
        rig.run(2_000)
        rig.treadmill.pressSpeedUp()
        rig.run(2_000)
        assertEquals(RoutePhase.RUNNING, rig.engine.status.phase, "${rig.engine.status}")
        assertEquals(81, rig.treadmill.speedTenthsKmh)
        // Спуск — 0 %.
        assertTrue(rig.runUntil(600_000) { rig.engine.status.distanceMeters > 1_600 })
        assertEquals(0, rig.treadmill.inclinePercent)
        assertTrue(rig.runUntil(300_000) { rig.engine.status.phase == RoutePhase.FINISHED })
        rig.run(60_000)
        assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase, "полотно їде далі")
        assertEquals(81, rig.treadmill.speedTenthsKmh)
        assertEquals(0, rig.stops())
        assertNull(rig.telemetry().automaticSource, "керування відпущено")
        assertTrue(rig.programCommands.all { it.startsWith("incline:") })
        assertTrue(rig.sent.none { it.command == CommandCode.SET_SPEED && it.speedTenthsKmh !in setOf(80, 100) }, "швидкість — лише людини")
    }

    @Test
    fun `a keypad incline button pauses the route until the human resumes it`() {
        val rig = Rig(climb)
        rig.humanStarts()
        assertTrue(rig.runUntil(200_000) { rig.treadmill.inclinePercent >= 4 })
        rig.treadmill.pressInclinePreset(1)
        assertTrue(rig.runUntil(3_000) { rig.engine.status.phase == RoutePhase.PAUSED }, "${rig.engine.status}")
        assertEquals(RoutePause.MANUAL, rig.engine.status.pause)
        val d = rig.engine.status.distanceMeters
        rig.run(20_000)
        assertEquals(1, rig.treadmill.inclinePercent, "на паузі маршрут не переписує людину")
        assertTrue(rig.engine.status.distanceMeters > d + 40, "дистанція йде")
        rig.humanResume()
        assertTrue(rig.runUntil(4_000) { rig.treadmill.inclinePercent == 2 }, "від фактичного нахилу — плавно вгору")
        assertEquals(RoutePhase.RUNNING, rig.engine.status.phase)
        assertEquals(0, rig.stops())
    }

    @Test
    fun `the profile limit caps the incline on the real link`() {
        val rig = Rig(climb, ProfileLimits(null, 3))
        rig.core.setLimits(TreadmillLimits.DEFAULT.copy(maxInclinePercent = 3))
        rig.humanStarts()
        assertTrue(rig.runUntil(400_000) { rig.engine.status.distanceMeters > 700 })
        assertEquals(3, rig.treadmill.inclinePercent)
        assertTrue(rig.engine.status.clippedNow)
        assertEquals(RoutePhase.RUNNING, rig.engine.status.phase)
    }

    @Test
    fun `the human stops the belt - route ends, no command of ours follows`() {
        val rig = Rig(climb)
        rig.humanStarts()
        rig.run(30_000)
        assertEquals(ResultCode.OK, rig.core.stop(app, rig.uiToken)) // STOP-ALLOWED: це «Стоп» людини (токен UI)
        assertTrue(rig.runUntil(15_000) { rig.engine.status.phase == RoutePhase.IDLE })
        val n = rig.programCommands.size
        rig.run(30_000)
        assertEquals(n, rig.programCommands.size)
        assertEquals(1, rig.stops(), "лише один STOP — людини")
    }
}
