package io.github.lakie.treadmill.console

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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Рушій програм з реальним ядром керування (`ControlCore`, арбітр, лінк) і віртуальною доріжкою
 * у віртуальному часі: токен PROGRAM, пауза від клавіатури, утримання після рестарту сервісу,
 * кінець програми — і жодного кадру STOP.
 */
class ProgramIntegrationTest {
    private val ours = setOf("aa11")
    private val app = Caller(10_001, "io.github.lakie.treadmill", ours)

    private inner class Rig {
        var nowMs = 0L
        val now get() = nowMs * 1_000_000L
        var core = ControlCore(ours, MemoryGrantStore(), clock = { nowMs })
        var link: TreadmillLink = core.newLink().also { core.attach(it) }
        val treadmill = VirtualTreadmill()
        val sent = ArrayList<CommandFrame>()
        private var nextTx = 0L
        private var nextUi = 0L
        var limits = ProfileLimits(null, null)
        val port = Port()
        val engine = ProgramEngine(port, { limits }, { nowMs })
        var uiToken = core.requestControl(app, ClientRole.UI, "ui").token

        /** Порт рушія в `:app`: окремий токен PROGRAM, запит ліниво. */
        inner class Port : ProgramPort {
            private var token = 0L
            private fun t(): Long {
                if (token <= 0) token = core.requestControl(app, ClientRole.PROGRAM, "program").token
                return token
            }

            override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int) = core.start(app, t(), targetSpeedTenthsKmh, targetInclinePercent)
            override fun setSpeed(speedTenthsKmh: Int) = core.setSpeed(app, t(), speedTenthsKmh)
            override fun setIncline(inclinePercent: Int) = core.setIncline(app, t(), inclinePercent)
            override fun release() {
                if (token > 0) core.releaseControl(app, token)
                token = 0
            }

            /** Програмний токен намагається зупинити полотно — для перевірки арбітра. */
            fun tryHalt(): Int = core.stop(app, t()) // STOP-ALLOWED: перевірка, що арбітр відкидає
            fun reset() {
                token = 0
            }
        }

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
                    nextUi += 120
                    engine.onTelemetry(telemetry())
                }
            }
        }

        fun runUntil(maxMs: Long, cond: () -> Boolean): Boolean {
            val end = nowMs + maxMs
            while (nowMs < end) {
                run(10)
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
                keyRemovedSinceIdle = s.keyRemovedSinceIdle,
            )
        }

        /** Рестарт процесу сервісу: нове ядро (утримання), новий лінк; доріжка їде далі. */
        fun restartService() {
            engine.onServiceLost()
            port.reset()
            core = ControlCore(ours, MemoryGrantStore(), clock = { nowMs })
            link = core.newLink().also { core.attach(it) }
            uiToken = core.requestControl(app, ClientRole.UI, "ui").token
        }

        /** «Продовжити» людини: сервіс знімає паузу й утримання, рушій повторює цілі. */
        fun humanResume() {
            assertEquals(ResultCode.OK, core.resume(app, uiToken))
            engine.resume()
        }

        fun stops() = sent.count { it.command == CommandCode.STOP }
    }

    private fun seg(seconds: Int, speed: Int, incline: Int, kind: SegmentKind = SegmentKind.WORK) =
        ProgramSegment(SegmentLength.Time(seconds), speed, incline, kind)

    private val short = Program(
        "short", "Коротка", "",
        listOf(seg(6, 50, 1, SegmentKind.WARMUP), seg(6, 80, 4), seg(6, 40, 0, SegmentKind.COOLDOWN)),
    )

    private fun Rig.startProgram(p: Program = short) {
        run(1_500) // кадри спокою знімають утримання нового лінку
        assertEquals(ResultCode.OK, engine.begin(p))
        assertTrue(runUntil(15_000) { engine.status.phase == ProgramPhase.RUNNING }, "програма не рушила: ${engine.status}")
        assertTrue(runUntil(5_000) { treadmill.speedTenthsKmh == 50 && treadmill.inclinePercent == 1 })
    }

    @Test
    fun `a program drives the treadmill through its segments and ends without a STOP`() {
        val rig = Rig()
        rig.startProgram()
        assertTrue(rig.runUntil(10_000) { rig.treadmill.speedTenthsKmh == 80 && rig.treadmill.inclinePercent == 4 })
        assertTrue(rig.runUntil(10_000) { rig.treadmill.speedTenthsKmh == 40 && rig.treadmill.inclinePercent == 0 })
        assertTrue(rig.runUntil(10_000) { rig.engine.status.phase == ProgramPhase.FINISHED })
        assertEquals(ProgramEngine.FINISHED_MESSAGE, rig.engine.status.message)
        rig.run(60_000)
        assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase, "полотно їде зі швидкістю заминки")
        assertEquals(40, rig.treadmill.speedTenthsKmh)
        assertEquals(0, rig.stops())
        assertEquals(null, rig.telemetry().automaticSource, "керування відпущено")
    }

    @Test
    fun `the arbiter refuses a STOP from the program token`() {
        val rig = Rig()
        rig.startProgram()
        assertEquals(ResultCode.NOT_ALLOWED, rig.port.tryHalt())
        rig.run(2_000)
        assertEquals(0, rig.stops())
        assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase)
    }

    @Test
    fun `a keypad button pauses the program until the human resumes it`() {
        val rig = Rig()
        rig.startProgram()
        rig.treadmill.pressSpeedUp() // ручне втручання з клавіатури
        assertTrue(rig.runUntil(3_000) { rig.engine.status.phase == ProgramPhase.PAUSED }, "${rig.engine.status}")
        assertEquals(ProgramPause.MANUAL, rig.engine.status.pause)
        rig.run(30_000)
        assertEquals(51, rig.treadmill.speedTenthsKmh, "на паузі програма не переписує людину")
        assertEquals(0, rig.engine.status.segmentIndex)

        rig.humanResume()
        assertTrue(rig.runUntil(2_000) { rig.treadmill.speedTenthsKmh == 50 })
        assertTrue(rig.runUntil(10_000) { rig.treadmill.speedTenthsKmh == 80 }, "сегменти йдуть далі")
        assertEquals(ProgramPhase.RUNNING, rig.engine.status.phase)
        assertEquals(0, rig.stops())
    }

    @Test
    fun `a screen change by the human pauses the program as well`() {
        val rig = Rig()
        rig.startProgram()
        val human = ConsoleController(object : TreadmillPort {
            override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int) = rig.core.start(app, rig.uiToken, targetSpeedTenthsKmh, targetInclinePercent)
            override fun setSpeed(speedTenthsKmh: Int) = rig.core.setSpeed(app, rig.uiToken, speedTenthsKmh)
            override fun setIncline(inclinePercent: Int) = rig.core.setIncline(app, rig.uiToken, inclinePercent)
        })
        human.onTelemetry(rig.telemetry())
        assertEquals(ResultCode.OK, human.speedPreset(60))
        assertTrue(rig.runUntil(3_000) { rig.engine.status.phase == ProgramPhase.PAUSED })
        rig.run(20_000)
        assertEquals(60, rig.treadmill.speedTenthsKmh)
    }

    @Test
    fun `after a service restart mid-program the hold keeps the program quiet until the human resumes`() {
        val rig = Rig()
        rig.startProgram()
        rig.run(2_000)
        rig.restartService()
        assertEquals(ProgramPause.SERVICE, rig.engine.status.pause)
        rig.run(20_000) // межа сегмента минула б
        assertEquals(50, rig.treadmill.speedTenthsKmh, "утримання: жодної команди програми")
        assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase)
        assertTrue(rig.telemetry().automaticPaused, "новий сервіс утримує автоматичні джерела")

        rig.humanResume()
        assertTrue(rig.runUntil(10_000) { rig.treadmill.speedTenthsKmh == 80 }, "${rig.engine.status}")
        assertEquals(0, rig.stops())
    }

    @Test
    fun `a resume without the service lifting the hold puts the program back on pause`() {
        val rig = Rig()
        rig.startProgram()
        rig.restartService()
        rig.run(1_000)
        rig.engine.resume() // рушій «продовжив», а сервіс утримання не знімав
        assertEquals(ProgramPhase.PAUSED, rig.engine.status.phase)
        assertEquals(ProgramPause.HOLD, rig.engine.status.pause)
        rig.run(20_000)
        assertEquals(50, rig.treadmill.speedTenthsKmh)
    }

    @Test
    fun `profile limits clip the program targets on the real link`() {
        val rig = Rig()
        rig.limits = ProfileLimits(maxSpeedTenthsKmh = 60, maxInclinePercent = 2)
        rig.startProgram()
        assertTrue(rig.runUntil(10_000) { rig.engine.status.segmentIndex == 1 })
        assertTrue(rig.runUntil(2_000) { rig.treadmill.speedTenthsKmh == 60 && rig.treadmill.inclinePercent == 2 })
        rig.run(1_000)
        assertEquals(60, rig.treadmill.speedTenthsKmh)
    }

    @Test
    fun `the human stop ends the program and the next start needs a human again`() {
        val rig = Rig()
        rig.startProgram()
        assertEquals(ResultCode.OK, rig.core.stop(app, rig.uiToken)) // STOP-ALLOWED: «Стоп» людини
        assertTrue(rig.runUntil(15_000) { rig.engine.status.phase == ProgramPhase.IDLE })
        assertEquals("Програму зупинено", rig.engine.status.message)
        val starts = rig.sent.count { it.command == CommandCode.START }
        rig.run(30_000)
        assertEquals(starts, rig.sent.count { it.command == CommandCode.START }, "програма сама не перезапускається")
        assertEquals(VirtualTreadmill.Phase.IDLE, rig.treadmill.phase)
    }
}
