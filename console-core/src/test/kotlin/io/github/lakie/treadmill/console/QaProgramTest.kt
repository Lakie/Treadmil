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
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue


/**
 * QA (Ламайло): рушій програм — атаки на інваріант «PROGRAM ніколи не зупиняє полотно», паузу,
 * «Продовжити» лише людиною, межі сегментів у паузі, лічильники, ліміти й гонки двох токенів.
 * Тести з `@Disabled("BUG-…")` падають на 506b2cf; опис — у звіті QA.
 */
class QaProgramTest {
    // ------------------------------------------------------------------ Рушій з фальшивим портом

    private class RecordingPort : ProgramPort {
        val calls = ArrayList<String>()
        var result = ProgramEngine.RESULT_OK
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = result.also { calls += "start:$targetSpeedTenthsKmh/$targetInclinePercent" }
        override fun setSpeed(speedTenthsKmh: Int): Int = result.also { calls += "speed:$speedTenthsKmh" }
        override fun setIncline(inclinePercent: Int): Int = result.also { calls += "incline:$inclinePercent" }
        override fun release() {
            calls += "release"
        }

        fun commands() = calls.filter { it != "release" }
    }

    private var clock = 100_000L
    private var lim = ProfileLimits(null, null)
    private val fake = RecordingPort()
    private val eng = ProgramEngine(fake, { lim }, { clock })

    private val idle = Telemetry(LinkStatus.CONNECTED, Belt.IDLE)
    private fun mv(elapsed: Int, meters: Int = elapsed, source: String? = "program", paused: Boolean = false, link: LinkStatus = LinkStatus.CONNECTED) =
        Telemetry(link, Belt.MOVING, speedTenthsKmh = 50, elapsedSeconds = elapsed, distanceMeters = meters, automaticSource = source, automaticPaused = paused)

    private fun tseg(seconds: Int, speed: Int, incline: Int) = ProgramSegment(SegmentLength.Time(seconds), speed, incline)
    private fun dseg(metres: Int, speed: Int, incline: Int) = ProgramSegment(SegmentLength.Distance(metres), speed, incline)
    private val timed = Program("t", "Т", "", listOf(tseg(60, 50, 1), tseg(60, 80, 3), tseg(30, 40, 0)))
    private val dist = Program("d", "Д", "", listOf(dseg(400, 50, 1), dseg(400, 80, 3), dseg(100, 40, 0)))

    private fun begun(p: Program, elapsed0: Int = 0, metres0: Int = 0) {
        eng.onTelemetry(idle)
        assertEquals(ProgramEngine.RESULT_OK, eng.begin(p))
        eng.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN, speedTenthsKmh = 2, automaticSource = "program"))
        eng.onTelemetry(mv(elapsed0, metres0))
        fake.calls.clear()
    }

    private fun feed(t: Telemetry) {
        clock += 1_000
        eng.onTelemetry(t)
    }

    /**
     * BUG-24 (minor, знайдено на 1627982, виправлено в 506b2cf): один хибний кадр (XOR пройшов, лічильник часу чи дистанції «стрибнув» менше
     * ніж на 120 с / 600 м) зараховується повністю, а повернення лічильника назад — просто 0.
     * Сегмент за часом проскакує до 2 хв, за дистанцією — до 600 м (на 5 км/год це 7 хв ходьби).
     * Очікування: приріст обмежено фізично можливим (час — проміжком між кадрами, дистанція —
     * швидкістю × часом із запасом) або підтверджено наступним кадром.
     */
    @Test
    fun `BUG-24 a single glitched frame does not advance the segment`() {
        begun(timed)
        for (s in 1..10) feed(mv(s, s))
        feed(mv(10 + 100, 10)) // хибний кадр
        for (s in 11..15) feed(mv(s, s))
        assertEquals(0, eng.status.segmentIndex, "сегмент 60 с проскочив за 15 с: ${eng.status}")
        val e2 = ProgramEngine(fake, { lim }, { clock })
        e2.onTelemetry(idle)
        e2.begin(dist)
        e2.onTelemetry(mv(0, 0))
        for (s in 1..10) { clock += 1_000; e2.onTelemetry(mv(s, s)) }
        clock += 1_000
        e2.onTelemetry(mv(11, 10 + 500))
        for (s in 12..15) { clock += 1_000; e2.onTelemetry(mv(s, s - 1)) }
        assertEquals(0, e2.status.segmentIndex, "сегмент 400 м проскочив за 15 м: ${e2.status}")
    }

    @Test
    fun `distance counter wrap and LOST frames with garbage counters neither skip a segment nor send commands`() {
        begun(dist, 0, 25_400)
        for (s in 1..150) feed(mv(s, (25_400 + s) % 25_600)) // переповнення b13*100+b14 на 25 600
        assertEquals(0, eng.status.segmentIndex)
        assertTrue(eng.status.segmentDone in 140..150, "${eng.status.segmentDone}")
        repeat(20) { feed(mv(9_999, 9_999, link = LinkStatus.LOST)) }
        feed(mv(0, 0)) // новий лінк: лічильники з нуля
        feed(mv(1, 1))
        assertEquals(0, eng.status.segmentIndex)
        assertEquals(emptyList(), fake.commands())
    }

    @Test
    fun `after STALE the caught-up progress crosses several boundaries with a single SET pair`() {
        begun(timed)
        for (s in 1..50) feed(mv(s))
        for (s in 51..100) feed(mv(s, link = LinkStatus.STALE))
        assertEquals(emptyList(), fake.commands())
        feed(mv(130)) // +80 с: межа 60 с і 120 с
        assertEquals(listOf("speed:40", "incline:0"), fake.commands())
    }

    @Test
    fun `a pause is never lifted by frames - ten minutes of any frames send nothing and the segment does not move`() {
        begun(timed)
        for (s in 1..10) feed(mv(s))
        feed(mv(11, paused = true))
        assertEquals(ProgramPhase.PAUSED, eng.status.phase)
        val r = Random(7)
        for (s in 12..600) {
            val src = listOf("program", null).random(r)
            feed(mv(s, source = src, paused = r.nextBoolean(), link = if (r.nextInt(10) == 0) LinkStatus.STALE else LinkStatus.CONNECTED))
        }
        assertEquals(ProgramPhase.PAUSED, eng.status.phase)
        assertEquals(0, eng.status.segmentIndex)
        assertEquals(10, eng.status.segmentDone)
        assertEquals(emptyList(), fake.commands())
        eng.resume()
        assertEquals(listOf("speed:50", "incline:1"), fake.commands(), "«Продовжити» повторює цілі поточного сегмента")
    }

    @Test
    fun `a hold seen in the frames freezes the boundary too, no command until resume`() {
        begun(timed)
        for (s in 1..50) feed(mv(s))
        feed(mv(51, source = null, paused = true))
        assertEquals(ProgramPause.HOLD, eng.status.pause)
        for (s in 52..200) feed(mv(s, source = null, paused = true))
        assertEquals(emptyList(), fake.commands())
    }

    @Test
    fun `a second manual change right after resume is still a pause once the grace ends, the segment clock stops`() {
        begun(timed)
        for (s in 1..10) feed(mv(s))
        feed(mv(11, paused = true))
        eng.resume()
        fake.calls.clear()
        for (s in 12..30) feed(mv(s, paused = true)) // людина знову натиснула кнопку — пауза в кожному кадрі
        assertEquals(ProgramPhase.PAUSED, eng.status.phase, "грація не може тривати вічно")
        assertTrue(eng.status.segmentDone <= 10 + 4, "рахунок сегмента йшов під час паузи: ${eng.status.segmentDone}")
        assertEquals(emptyList(), fake.commands())
    }

    @Test
    fun `resume outside a pause sends nothing - not while running, not after the end, not while starting`() {
        eng.onTelemetry(idle)
        eng.begin(timed)
        fake.calls.clear()
        eng.resume()
        assertEquals(ProgramPhase.STARTING, eng.status.phase)
        eng.onTelemetry(mv(0))
        for (s in 1..20) feed(mv(s))
        eng.resume()
        for (s in 21..200) feed(mv(s))
        assertEquals(ProgramPhase.FINISHED, eng.status.phase)
        val afterEnd = fake.calls.size
        eng.resume()
        for (s in 201..400) feed(mv(s, source = null))
        assertEquals(ProgramPhase.FINISHED, eng.status.phase, "«Продовжити» після кінця не повертає програму")
        assertEquals(afterEnd, fake.calls.size, "${fake.calls.drop(afterEnd)}")
        assertEquals(listOf("speed:80", "incline:3", "speed:40", "incline:0", "release"), fake.calls, "жодної зайвої команди від resume")
    }

    @Test
    fun `begin is refused while the belt state is unknown or counting down, even with a link`() {
        eng.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.UNKNOWN))
        assertEquals(ProgramEngine.RESULT_NOT_IDLE, eng.begin(timed))
        clock += 60_000
        eng.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.UNKNOWN))
        assertEquals(ProgramEngine.RESULT_NOT_IDLE, eng.begin(timed))
        assertEquals(emptyList(), fake.calls)
    }

    @Test
    fun `resume during a frame without motion re-sends the segment targets on the next moving frame`() {
        begun(timed)
        for (s in 1..10) feed(mv(s))
        feed(mv(11, paused = true))
        feed(Telemetry(LinkStatus.CONNECTED, Belt.UNKNOWN))
        eng.resume()
        assertEquals(emptyList(), fake.commands())
        feed(mv(12))
        assertEquals(listOf("speed:50", "incline:1"), fake.commands())
    }

    @Test
    fun `cancel in any phase only releases, release happens once, nothing else is sent`() {
        for (step in 0..4) {
            val port = RecordingPort()
            var now = 0L
            val e = ProgramEngine(port, { lim }, { now })
            e.onTelemetry(idle)
            e.begin(timed)
            if (step >= 1) e.onTelemetry(mv(0))
            if (step >= 2) { now += 61_000; e.onTelemetry(mv(61)) }
            if (step >= 3) e.onTelemetry(mv(62, paused = true))
            if (step >= 4) { e.resume(); now += 200_000; e.onTelemetry(mv(63)); e.onTelemetry(mv(180)) }
            e.cancel()
            e.cancel()
            assertEquals(1, port.calls.count { it == "release" }, "крок $step: ${port.calls}")
            assertTrue(port.calls.none { it.startsWith("start") && port.calls.indexOf(it) > 0 })
        }
    }

    @Test
    fun `incline limit 0 is a real limit for START, segments and resume`() {
        lim = ProfileLimits(maxSpeedTenthsKmh = 45, maxInclinePercent = 0)
        eng.onTelemetry(idle)
        eng.begin(BuiltInPrograms.HILLS)
        assertTrue(fake.calls.first().endsWith("/0"), fake.calls.first())
        eng.onTelemetry(mv(0))
        for (s in 1..4_000) feed(mv(s))
        val inclines = fake.calls.filter { it.startsWith("incline:") }.toSet()
        val speeds = fake.calls.filter { it.startsWith("speed:") }.map { it.substringAfter(':').toInt() }
        assertEquals(setOf("incline:0"), inclines)
        assertTrue(speeds.all { it <= 45 }, speeds.toString())
    }

    // ------------------------------------------------------------------ З реальним ядром і доріжкою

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
        run(1_500)
        assertEquals(ResultCode.OK, engine.begin(p))
        assertTrue(runUntil(15_000) { engine.status.phase == ProgramPhase.RUNNING }, "програма не рушила: ${engine.status}")
        assertTrue(runUntil(5_000) { treadmill.speedTenthsKmh == 50 && treadmill.inclinePercent == 1 })
    }

    @Test
    fun `death of the program client mid-run - no STOP, the belt keeps its speed, the token is gone`() {
        val rig = Rig()
        rig.startProgram()
        rig.core.clientDied("program")
        val before = rig.sent.size
        rig.run(20_000)
        assertEquals(0, rig.stops())
        assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase)
        assertTrue(rig.sent.drop(before).none { it.command == CommandCode.STOP || it.command == CommandCode.START })
    }

    @Test
    fun `finishing the program by the human during the countdown sends no STOP`() {
        val rig = Rig()
        rig.run(1_500)
        assertEquals(ResultCode.OK, rig.engine.begin(short))
        assertTrue(rig.runUntil(3_000) { rig.telemetry().belt == Belt.COUNTDOWN })
        rig.engine.cancel()
        rig.run(20_000)
        assertEquals(0, rig.stops())
        assertEquals(ProgramPhase.IDLE, rig.engine.status.phase)
    }

    @Test
    fun `a service restart during the countdown pauses the program, nothing is sent until the human resumes`() {
        val rig = Rig()
        rig.run(1_500)
        assertEquals(ResultCode.OK, rig.engine.begin(short))
        assertTrue(rig.runUntil(3_000) { rig.telemetry().belt == Belt.COUNTDOWN })
        rig.restartService()
        assertEquals(ProgramPause.SERVICE, rig.engine.status.pause)
        val before = rig.sent.size
        rig.run(30_000)
        assertEquals(0, rig.stops())
        assertTrue(rig.sent.drop(before).none { it.command == CommandCode.SET_SPEED || it.command == CommandCode.SET_INCLINE || it.command == CommandCode.STOP }, "${rig.sent.drop(before).map { it.command }.toSet()}")
    }

    @Test
    fun `two tokens racing - random human screen changes and resumes against the program never give a STOP, and after a human change the program is quiet until resumed`() {
        repeat(8) { seed ->
            val r = Random(seed)
            val rig = Rig()
            rig.startProgram(Program("long", "Довга", "", listOf(seg(5, 50, 1)) + List(12) { seg(5, 50 + (it % 4) * 10, it % 5) }))
            repeat(40) {
                when (r.nextInt(4)) {
                    0 -> rig.core.setSpeed(app, rig.uiToken, 40 + r.nextInt(40))
                    1 -> rig.core.setIncline(app, rig.uiToken, r.nextInt(6))
                    2 -> if (rig.engine.status.phase == ProgramPhase.PAUSED) rig.humanResume()
                    else -> Unit
                }
                val waited = r.nextLong(50, 3_000)
                rig.run(waited)
                if (waited >= 1_500 && rig.engine.status.phase == ProgramPhase.PAUSED) {
                    val mark = rig.sent.size
                    val sp = rig.treadmill.speedTenthsKmh
                    rig.run(1_500)
                    assertEquals(sp, rig.treadmill.speedTenthsKmh, "сценарій $seed: пауза, а програма змінила швидкість")
                    assertTrue(rig.sent.size >= mark)
                }
            }
            assertEquals(0, rig.stops(), "сценарій $seed")
            assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase, "сценарій $seed")
        }
    }

    @Test
    fun `incline limit 0 on the real link keeps the belt flat through the whole program`() {
        val rig = Rig()
        rig.limits = ProfileLimits(maxSpeedTenthsKmh = null, maxInclinePercent = 0)
        rig.run(1_500)
        assertEquals(ResultCode.OK, rig.engine.begin(short))
        rig.runUntil(40_000) { rig.engine.status.phase == ProgramPhase.FINISHED }
        assertEquals(ProgramPhase.FINISHED, rig.engine.status.phase)
        assertEquals(0, rig.treadmill.inclinePercent)
        assertTrue(rig.sent.none { it.command == CommandCode.SET_INCLINE && it.inclinePercent > 0 })
        assertEquals(0, rig.stops())
    }
}
