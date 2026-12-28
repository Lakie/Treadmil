package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.HeartRateSignal
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramPort
import io.github.lakie.treadmill.console.ProgramSegment
import io.github.lakie.treadmill.console.RampPolicy
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.SegmentLength
import io.github.lakie.treadmill.console.Telemetry
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Рушій програм з опціями бібліотеки: плавні переходи, попередження, підтвердження, пульс, заминка. */
class LibraryEngineTest {
    private class RecordingPort : ProgramPort {
        val calls = ArrayList<String>()
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0.also { calls += "start:$targetSpeedTenthsKmh/$targetInclinePercent" }
        override fun setSpeed(speedTenthsKmh: Int): Int = 0.also { calls += "speed:$speedTenthsKmh" }
        override fun setIncline(inclinePercent: Int): Int = 0.also { calls += "incline:$inclinePercent" }
        override fun release() {
            calls += "release"
        }

        fun speeds() = calls.filter { it.startsWith("speed:") }.map { it.substringAfter(':').toInt() }
        fun inclines() = calls.filter { it.startsWith("incline:") }.map { it.substringAfter(':').toInt() }
    }

    private var now = 100_000L
    private var limits = ProfileLimits(null, null)
    private val port = RecordingPort()
    private val engine = ProgramEngine(port, { limits }, { now })
    private val speeds = PersonalSpeeds(mapOf(SpeedRef.E to 25, SpeedRef.W to 35, SpeedRef.B to 50, SpeedRef.J to 80, SpeedRef.M to 95, SpeedRef.H to 120, SpeedRef.T to 110))

    private var actualSpeed = 25
    private var actualIncline = 0
    private var hr = 0

    private fun moving(elapsed: Int, paused: Boolean = false, source: String? = "program") = Telemetry(
        LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = actualSpeed, inclinePercent = actualIncline, elapsedSeconds = elapsed,
        distanceMeters = elapsed, heartRateBpm = hr, automaticSource = source, automaticPaused = paused,
    )

    private fun program(id: String): Program = assertIs<Resolution.Ready>(WorkoutResolver.resolve(WorkoutCatalog.get(id), speeds, limits)).program

    private fun started(p: Program) {
        engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
        assertEquals(ProgramEngine.RESULT_OK, engine.begin(p))
        engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN, speedTenthsKmh = 3, automaticSource = "program"))
        engine.onTelemetry(moving(0))
        port.calls.clear()
    }

    private var t = 0

    /** Кадри щосекунди до [to]; фактична швидкість «доріжки» йде за останньою командою. */
    private fun runTo(to: Int) {
        while (t < to) {
            t++
            now += 1_000
            engine.onTelemetry(moving(t))
            port.speeds().lastOrNull()?.let { actualSpeed = it }
            port.inclines().lastOrNull()?.let { actualIncline = it }
        }
    }

    @Test
    fun `transitions are ramped and never jump more than the allowed step`() {
        for (id in listOf("walk_intervals_1", "hiit_30_60", "protocol_12330", "norwegian_4x4", "hill_pyramid", "c25k_w01_s01")) {
            val e = ProgramEngine(port, { limits }, { now })
            port.calls.clear()
            e.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
            val p = program(id)
            assertEquals(ProgramEngine.RESULT_OK, e.begin(p))
            e.onTelemetry(moving(0))
            var lastSpeed = p.segments.first().speedTenthsKmh
            var lastIncline = 0
            for (s in 1..p.estimatedSeconds + 30) {
                now += 1_000
                e.onTelemetry(moving(s))
            }
            for (c in port.calls) {
                when {
                    c.startsWith("speed:") -> c.substringAfter(':').toInt().also { assertTrue(Math.abs(it - lastSpeed) <= RampPolicy.LIBRARY.speedStepTenths, "$id: $lastSpeed → $it"); lastSpeed = it }
                    c.startsWith("incline:") -> c.substringAfter(':').toInt().also { assertTrue(Math.abs(it - lastIncline) <= RampPolicy.LIBRARY.inclineStep, "$id: нахил $lastIncline → $it"); lastIncline = it }
                }
            }
            assertEquals(ProgramPhase.FINISHED, e.status.phase, id)
            assertEquals(p.segments.last().speedTenthsKmh, lastSpeed, "$id: заминка досягнута")
            assertEquals(0, lastIncline, id)
            assertTrue(port.calls.contains("release"), id)
        }
    }

    @Test
    fun `the ramp reaches each target within the segment, one step every 2 s`() {
        started(program("walk_intervals_1"))
        runTo(300) // межа WU → B 5,0
        assertEquals(listOf("speed:35", "incline:0"), port.calls)
        runTo(301)
        assertEquals(listOf("speed:35", "incline:0"), port.calls, "наступний крок — через 2 с")
        runTo(302)
        assertEquals(listOf("speed:35", "incline:0", "speed:45"), port.calls)
        runTo(304)
        assertEquals(listOf(35, 45, 50), port.speeds())
        runTo(330)
        assertEquals(listOf(35, 45, 50), port.speeds(), "ціль досягнута — команд більше немає")
    }

    @Test
    fun `an increase is announced a few seconds ahead and can be declined or reduced`() {
        started(program("walk_intervals_1"))
        runTo(289)
        assertNull(engine.status.upcoming)
        runTo(290)
        val u = assertNotNull(engine.status.upcoming)
        assertEquals(50 to 0, u.speedTenthsKmh to u.inclinePercent)
        assertEquals(10, u.secondsLeft)
        assertFalse(u.needsConfirm)
        port.calls.clear()
        assertTrue(engine.declineIncrease())
        assertTrue(port.calls.isEmpty(), "відмова нічого не шле")
        assertNull(engine.status.upcoming)
        runTo(310)
        assertEquals(25, engine.status.targetSpeedTenthsKmh, "сегмент B лишився на поточній цілі E")
        assertTrue(port.speeds().all { it == 25 })
        assertTrue(engine.status.adapted)
        // Наступна межа: W 3,5 вище за E — знову попередження; «Зменшити» — половина підвищення.
        runTo(350)
        assertNotNull(engine.status.upcoming)
        assertTrue(engine.reduceIncrease())
        runTo(370)
        assertEquals(30, engine.status.targetSpeedTenthsKmh)
    }

    @Test
    fun `L0 holds an increase until a human confirms it`() {
        started(program("start_15"))
        runTo(295)
        assertTrue(assertNotNull(engine.status.upcoming).needsConfirm)
        runTo(310)
        assertEquals(25, engine.status.targetSpeedTenthsKmh, "без підтвердження швидкість не росте")
        assertTrue(port.speeds().all { it <= 25 })
        assertEquals(35, assertNotNull(engine.status.held).speedTenthsKmh)
        port.calls.clear()
        assertEquals(ProgramEngine.RESULT_OK, engine.confirmIncrease())
        assertEquals(listOf("speed:35", "incline:0"), port.calls)
        assertNull(engine.status.held)
        assertEquals(35, engine.status.targetSpeedTenthsKmh)
    }

    @Test
    fun `L0 confirmed ahead of the boundary raises the load without a hold`() {
        started(program("start_15"))
        runTo(295)
        engine.confirmIncrease()
        runTo(304)
        assertNull(engine.status.held)
        assertEquals(35, engine.status.targetSpeedTenthsKmh)
        assertFalse(engine.status.adapted)
    }

    private fun hrProgram() = Program(
        "hr", "Пульс", "", listOf(
            ProgramSegment(SegmentLength.Time(60), 40, 0, SegmentKind.WARMUP),
            ProgramSegment(SegmentLength.Time(60), 60, 0, SegmentKind.WORK, targetHrBpm = 110..130),
            ProgramSegment(SegmentLength.Time(60), 40, 0, SegmentKind.COOLDOWN),
        ),
        ramp = RampPolicy.LIBRARY, warnBeforeIncreaseSeconds = 10,
    )

    @Test
    fun `without a fresh heart rate an HR-target segment does not raise the load and shows signal loss`() {
        actualSpeed = 40
        started(hrProgram())
        runTo(70)
        assertEquals(40, engine.status.targetSpeedTenthsKmh)
        assertNotNull(engine.status.held)
        assertEquals(HeartRateSignal.LOST, engine.status.heartRate)
        assertTrue(port.speeds().all { it <= 40 })
        assertEquals(ProgramPhase.RUNNING, engine.status.phase, "без пульсу — не зупинка й не пауза: полотно їде як було")
        assertFalse(port.calls.any { it.contains("stop", ignoreCase = true) })
    }

    @Test
    fun `with a fresh heart rate the HR-target segment runs as planned, and a stale one is shown as lost`() {
        actualSpeed = 40
        hr = 120
        started(hrProgram())
        runTo(64)
        assertNull(engine.status.held)
        assertEquals(60, engine.status.targetSpeedTenthsKmh)
        assertEquals(HeartRateSignal.OK, engine.status.heartRate)
        hr = 0
        runTo(66)
        assertEquals(HeartRateSignal.OK, engine.status.heartRate, "до 5 с — ще свіжий")
        runTo(72)
        assertEquals(HeartRateSignal.LOST, engine.status.heartRate)
        assertEquals(60, engine.status.targetSpeedTenthsKmh, "втрата пульсу не знижує й не зупиняє — лише не підвищує")
    }

    @Test
    fun `a manual reduction stays until a human resumes, and resume eased keeps it as a ceiling`() {
        started(program("walk_intervals_1"))
        runTo(310)
        // Людина знизила швидкість клавіатурою: арбітр ставить програму на паузу.
        actualSpeed = 40
        t++
        now += 1_000
        engine.onTelemetry(moving(t, paused = true))
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        port.calls.clear()
        for (i in 1..200) {
            t++
            now += 1_000
            engine.onTelemetry(moving(t, paused = true))
        }
        assertTrue(port.calls.isEmpty(), "наступні сегменти не скасовують ручне зниження без людини")
        engine.resumeEased()
        assertEquals(40, engine.status.targetSpeedTenthsKmh)
        assertTrue(engine.status.adapted)
        runTo(t + 400)
        assertTrue(port.speeds().all { it <= 40 }, port.speeds().toString())
    }

    @Test
    fun `cooldown on a human request skips the rest and the program ends without a stop`() {
        started(program("walk_intervals_1"))
        runTo(400)
        port.calls.clear()
        engine.toCooldown()
        assertEquals(SegmentKind.COOLDOWN, engine.status.segment?.kind)
        assertTrue(engine.status.endedEarly)
        runTo(t + 310)
        assertEquals(ProgramPhase.FINISHED, engine.status.phase)
        assertEquals(25, port.speeds().last())
        assertEquals("release", port.calls.last())
        runTo(t + 600)
        assertEquals("release", port.calls.last(), "після кінця — нічого, полотно їде на швидкості заминки")
    }

    @Test
    fun `heart rate lost in the middle of a ramp holds the climb, it does not continue`() {
        val p = Program(
            "hr-ramp", "Пульс", "", listOf(
                ProgramSegment(SegmentLength.Time(60), 40, 0, SegmentKind.WARMUP),
                ProgramSegment(SegmentLength.Time(120), 100, 0, SegmentKind.WORK, targetHrBpm = 110..130),
                ProgramSegment(SegmentLength.Time(60), 40, 0, SegmentKind.COOLDOWN),
            ),
            ramp = RampPolicy.LIBRARY, warnBeforeIncreaseSeconds = 10,
        )
        started(p)
        hr = 120
        runTo(64) // розгін 4,0 → 10,0 почався з пульсом
        val reached = actualSpeed
        assertTrue(reached in 41..99, "$reached")
        hr = 0
        runTo(90)
        // Пульс вважається свіжим ще 5 с: за цей час — не більше трьох кроків по 1 км/год.
        assertTrue(port.speeds().last() <= reached + 30, "${port.speeds()}")
        assertTrue(port.speeds().last() < 100, "${port.speeds()}")
        val held = actualSpeed
        runTo(110)
        assertEquals(held, actualSpeed, "без свіжого пульсу розгін не продовжується")
        hr = 120
        runTo(130)
        assertEquals(100, actualSpeed, "пульс повернувся — розгін далі")
    }

    @Test
    fun `speed and incline in opposite directions change one after another, the decrease first`() {
        val p = Program(
            "opp", "Протилежні", "", listOf(
                ProgramSegment(SegmentLength.Time(60), 40, 3, SegmentKind.WARMUP),
                ProgramSegment(SegmentLength.Time(60), 50, 1, SegmentKind.WORK),
                ProgramSegment(SegmentLength.Time(60), 30, 0, SegmentKind.COOLDOWN),
            ),
            ramp = RampPolicy.LIBRARY,
        )
        actualSpeed = 40
        actualIncline = 3
        started(p)
        runTo(70)
        val i = port.calls.indexOfFirst { it == "speed:50" }
        val firstIncline = port.calls.indexOfFirst { it.startsWith("incline:") && it != "incline:3" }
        assertTrue(firstIncline in 0 until i, "спершу знижується нахил: ${port.calls}")
        val upBeforeDown = port.calls.takeWhile { it != "incline:1" }.any { it.startsWith("speed:") && it.substringAfter(':').toInt() > 40 }
        assertFalse(upBeforeDown, "швидкість росте лише після зниження нахилу: ${port.calls}")
    }

    @Test
    fun `L0 early cooldown below E never raises the speed back to E`() {
        started(program("start_15"))
        runTo(295)
        engine.confirmIncrease()
        runTo(320)
        assertEquals(35, actualSpeed)
        // Людина знизила швидкість до 2,0 (нижче E 2,5): пауза; далі — «Легка заминка».
        actualSpeed = 20
        t++
        now += 1_000
        engine.onTelemetry(moving(t, paused = true))
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        port.calls.clear()
        engine.toCooldown()
        assertEquals(SegmentKind.COOLDOWN, engine.status.segment?.kind)
        assertEquals(20, engine.status.targetSpeedTenthsKmh, "заминка = min(E, фактична)")
        runTo(t + 400)
        assertTrue(port.speeds().all { it <= 20 }, "${port.speeds()}")
        assertTrue(port.calls.none { it.startsWith("start") })
        assertEquals(ProgramPhase.FINISHED, engine.status.phase)
    }

    @Test
    fun `early cooldown above E steps down to E`() {
        started(program("start_15"))
        runTo(295)
        engine.confirmIncrease()
        runTo(320)
        port.calls.clear()
        engine.toCooldown()
        assertEquals(25, engine.status.targetSpeedTenthsKmh)
        runTo(t + 30)
        assertEquals(25, port.speeds().last())
        assertTrue(port.speeds().all { it in 25..35 })
    }

    @Test
    fun `the tracker records original, adapted and early-ended runs`() {
        val p = program("walk_intervals_1")
        val ready = assertIs<Resolution.Ready>(WorkoutResolver.resolve(WorkoutCatalog.get("walk_intervals_1"), speeds, limits))
        val tracker = WorkoutRunTracker()
        tracker.begin(LibraryRun(ready, PlanRef("plan_b", "main", 0, 1)))
        started(p)
        tracker.onStatus(engine.status)
        while (t < 1330) {
            runTo(t + 1)
            tracker.onStatus(engine.status)
        }
        val ok = assertNotNull(tracker.complete())
        assertEquals(SessionStatus.COMPLETED_AS_PLANNED, ok.status)
        assertEquals(Variant.ORIGINAL, ok.variant)
        assertEquals("", ok.deviation)
        assertEquals(PlanRef("plan_b", "main", 0, 1), ok.plan)
        assertNull(tracker.complete(), "один запис на запуск")

        val early = WorkoutRunTracker()
        early.begin(LibraryRun(ready, null))
        early.onStatus(engine.status.copy(phase = ProgramPhase.RUNNING, segmentIndex = 3))
        val r = assertNotNull(early.complete())
        assertEquals(SessionStatus.ENDED_EARLY, r.status)
        assertTrue(r.deviation.contains("сегмент 4 із 10"))

        val adapted = WorkoutRunTracker()
        adapted.begin(LibraryRun(ready, null))
        adapted.onStatus(engine.status.copy(phase = ProgramPhase.FINISHED, adapted = true))
        assertEquals(SessionStatus.COMPLETED_ADAPTED, assertNotNull(adapted.complete()).status)
    }

    @Test
    fun `random frames and human actions on library programs never stop the belt and never jump`() {
        repeat(30) { seed ->
            val r = Random(seed)
            val port = RecordingPort()
            val e = ProgramEngine(port, { limits }, { now })
            val p = program(WorkoutCatalog.BASE.filter { it.speedRefs.isNotEmpty() || it.hasFixedSpeed }.random(r).id)
            e.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
            e.begin(p)
            var el = 0
            repeat(1500) {
                now += r.nextLong(200, 2500)
                el += r.nextInt(0, 3)
                val frame = when (r.nextInt(20)) {
                    0 -> Telemetry(LinkStatus.STALE, Belt.MOVING)
                    1 -> moving(el, paused = true)
                    else -> moving(el)
                }.copy(heartRateBpm = if (r.nextBoolean()) 120 else 0)
                e.onTelemetry(frame)
                when (r.nextInt(40)) {
                    0 -> e.declineIncrease()
                    1 -> e.reduceIncrease()
                    2 -> e.confirmIncrease()
                    3 -> e.resumeEased()
                    4 -> e.resume()
                    5 -> e.toCooldown()
                }
            }
            assertTrue(port.calls.none { it.contains("stop", ignoreCase = true) }, "сценарій $seed")
            assertTrue(port.calls.count { it.startsWith("start") } == 1, "START лише з begin, сценарій $seed")
        }
    }

    /** Бібліотека не має шляху до зупинки: код пакета не згадує stop і не бере порт людини. */
    @Test
    fun `library sources never mention a stop and do not use the human port`() {
        val dir = File("src/main/kotlin/io/github/lakie/treadmill/console/library")
        val files = dir.listFiles { f -> f.extension == "kt" }!!.toList()
        assertTrue(files.size >= 6)
        for (f in files) {
            val code = f.readText()
                .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
                .lines().joinToString("\n") { it.substringBefore("//") }
                .replace(Regex(""""[^"]*""""), "")
            assertFalse(Regex("""(?i)stop""").containsMatchIn(code), "${f.name} згадує stop у коді")
            assertFalse(code.contains("TreadmillPort") || code.contains("ConsoleController("), "${f.name} не користується портом людини")
        }
    }
}
