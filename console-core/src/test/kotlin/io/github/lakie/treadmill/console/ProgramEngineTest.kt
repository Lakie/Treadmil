package io.github.lakie.treadmill.console

import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProgramEngineTest {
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

    private var now = 100_000L
    private var limits = ProfileLimits(null, null)
    private val port = RecordingPort()
    private val engine = ProgramEngine(port, { limits }, { now })

    private val idle = Telemetry(LinkStatus.CONNECTED, Belt.IDLE)
    private fun countdown(digit: Int = 3) = Telemetry(LinkStatus.CONNECTED, Belt.COUNTDOWN, speedTenthsKmh = digit, automaticSource = "program")
    private fun moving(elapsed: Int, meters: Int = elapsed, source: String? = "program", paused: Boolean = false, speed: Int = 50) =
        Telemetry(LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = speed, elapsedSeconds = elapsed, distanceMeters = meters, automaticSource = source, automaticPaused = paused)

    private fun seg(seconds: Int, speed: Int, incline: Int) = ProgramSegment(SegmentLength.Time(seconds), speed, incline)
    private val simple = Program("t", "Тест", "", listOf(seg(10, 50, 1), seg(10, 80, 3), seg(5, 40, 0)))

    /** Старт програми і рух від elapsed = 0 (кадри щосекунди). */
    private fun started(p: Program = simple) {
        engine.onTelemetry(idle)
        assertEquals(ProgramEngine.RESULT_OK, engine.begin(p))
        engine.onTelemetry(countdown(3))
        engine.onTelemetry(countdown(1))
        engine.onTelemetry(moving(0))
        port.calls.clear()
    }

    private fun run(from: Int, to: Int, frame: (Int) -> Telemetry = { moving(it) }) {
        for (s in from..to) {
            now += 1_000
            engine.onTelemetry(frame(s))
        }
    }

    // ------------------------------------------------------------------ Модель

    @Test
    fun `built-in programs keep to 10 kmh and 10 percent and end with a walking cooldown`() {
        assertEquals(listOf("Інтервали 1/1", "Пагорби", "Ходьба 30 хв", "Жироспалювання"), BuiltInPrograms.ALL.map { it.name })
        assertEquals(BuiltInPrograms.ALL.size, BuiltInPrograms.ALL.map { it.id }.toSet().size)
        for (p in BuiltInPrograms.ALL) {
            assertTrue(p.builtIn)
            assertTrue(p.maxSpeedTenthsKmh <= BuiltInPrograms.MAX_SPEED_TENTHS, p.name)
            assertTrue(p.maxInclinePercent <= BuiltInPrograms.MAX_INCLINE, p.name)
            assertEquals(SegmentKind.WARMUP, p.segments.first().kind, p.name)
            val last = p.segments.last()
            assertEquals(SegmentKind.COOLDOWN, last.kind, p.name)
            assertTrue(last.speedTenthsKmh <= 45 && last.inclinePercent == 0, p.name)
            assertEquals(p, BuiltInPrograms.byId(p.id))
        }
        assertEquals(30 * 60, BuiltInPrograms.WALK_30.estimatedSeconds)
        assertEquals(25 * 60, BuiltInPrograms.INTERVALS.estimatedSeconds)
    }

    @Test
    fun `a program is validated and distance segments are estimated by their speed`() {
        val d = ProgramSegment(SegmentLength.Distance(1000), 60, 0)
        assertEquals(600, d.estimatedSeconds) // 1 км на 6 км/год — 10 хв
        assertTrue(runCatching { Program("x", "X", "", emptyList()) }.isFailure)
        assertTrue(runCatching { Program("x", "X", "", listOf(seg(0, 50, 0))) }.isFailure)
        assertTrue(runCatching { Program("x", "X", "", listOf(seg(10, 5, 0))) }.isFailure)
        assertTrue(runCatching { Program("x", "X", "", listOf(seg(10, 50, 16))) }.isFailure)
    }

    @Test
    fun `the chart lays segments out by duration and follows the program`() {
        val bars = ProgramChart.bars(simple, ProfileLimits(maxSpeedTenthsKmh = 60, maxInclinePercent = null))
        assertEquals(listOf(0f, 0.4f, 0.8f), bars.map { it.start })
        assertEquals(1f, bars.last().end)
        assertEquals(listOf(50f / 60, 1f, 40f / 60), bars.map { it.speed }, "ціль після ліміту, шкала від найбільшої")
        assertEquals(3f / 15, bars[1].incline)
        assertEquals(0f, ProgramChart.position(engine.status))
        started()
        run(1, 15)
        assertEquals(0.6f, ProgramChart.position(engine.status))
    }

    // ------------------------------------------------------------------ Старт

    @Test
    fun `nothing is sent until a human begins a program, whatever the frames say`() {
        repeat(30) { seed ->
            val r = Random(seed)
            repeat(400) {
                now += r.nextLong(0, 1500)
                engine.onTelemetry(randomTelemetry(r))
                if (r.nextInt(10) == 0) engine.resume()
                if (r.nextInt(10) == 0) engine.cancel()
                if (r.nextInt(20) == 0) engine.onServiceLost()
            }
        }
        assertEquals(emptyList(), port.calls)
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
    }

    @Test
    fun `begin sends a single START with the first segment targets, then the treadmill counts down`() {
        engine.onTelemetry(idle)
        assertEquals(ProgramEngine.RESULT_OK, engine.begin(simple))
        assertEquals(listOf("start:50/1"), port.calls)
        assertEquals(ProgramPhase.STARTING, engine.status.phase)
        engine.onTelemetry(countdown(3))
        engine.onTelemetry(countdown(2))
        engine.onTelemetry(moving(0))
        assertEquals(ProgramPhase.RUNNING, engine.status.phase)
        assertEquals(listOf("start:50/1"), port.calls, "після відліку цілі вже в START — повторно не шлемо")
        assertEquals(ProgramEngine.RESULT_BUSY, engine.begin(simple), "друга програма поверх першої — ні")
    }

    @Test
    fun `begin is refused without a link, while moving and just after the belt stopped`() {
        assertEquals(ProgramEngine.RESULT_NO_LINK, engine.begin(simple))
        engine.onTelemetry(moving(5, source = null))
        assertEquals(ProgramEngine.RESULT_NOT_IDLE, engine.begin(simple))
        engine.onTelemetry(idle)
        now += 1_000
        assertEquals(ProgramEngine.RESULT_NOT_IDLE, engine.begin(simple), "нервовий дотик після «Стоп» (BUG-20)")
        assertEquals(emptyList(), port.calls)
        now += 1_500
        assertEquals(ProgramEngine.RESULT_OK, engine.begin(simple))
    }

    @Test
    fun `a refused START releases the program token and leaves no program`() {
        engine.onTelemetry(idle)
        port.result = 4 // ключ вийнято
        assertEquals(4, engine.begin(simple))
        assertEquals(listOf("start:50/1", "release"), port.calls)
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
    }

    @Test
    fun `a START the treadmill ignored times out quietly and a cancelled countdown ends the program`() {
        engine.onTelemetry(idle)
        engine.begin(simple)
        now += ProgramEngine.START_TIMEOUT_MS + 1
        engine.onTelemetry(idle)
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
        assertNull(engine.status.message, "причину пояснює StartFeedback")
        assertEquals(listOf("start:50/1", "release"), port.calls)

        port.calls.clear()
        engine.begin(simple)
        engine.onTelemetry(countdown(3))
        engine.onTelemetry(idle) // «Скасувати» на відліку
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
        assertEquals(listOf("start:50/1", "release"), port.calls)
    }

    // ------------------------------------------------------------------ Сегменти

    @Test
    fun `segment boundaries send SET_SPEED and SET_INCLINE once each`() {
        started()
        run(1, 9)
        assertEquals(emptyList(), port.calls)
        assertEquals(9, engine.status.segmentDone)
        run(10, 10)
        assertEquals(listOf("speed:80", "incline:3"), port.calls)
        assertEquals(1, engine.status.segmentIndex)
        run(11, 19)
        assertEquals(2, port.calls.size)
        run(20, 20)
        assertEquals(listOf("speed:80", "incline:3", "speed:40", "incline:0"), port.calls)
        assertEquals(2, engine.status.segmentIndex)
        assertEquals(5, engine.status.segmentRemaining)
    }

    @Test
    fun `distance segments advance by metres and the leftover carries into the next one`() {
        val p = Program("d", "Д", "", listOf(
            ProgramSegment(SegmentLength.Distance(100), 50, 0),
            ProgramSegment(SegmentLength.Distance(50), 70, 2),
            seg(60, 40, 0),
        ))
        started(p)
        run(1, 9) { moving(it, meters = it * 10) }
        assertEquals(emptyList(), port.calls)
        run(10, 10) { moving(it, meters = 103) } // 3 м надлишку
        assertEquals(listOf("speed:70", "incline:2"), port.calls)
        assertEquals(3, engine.status.segmentDone)
        run(11, 13) { moving(it, meters = 103 + (it - 10) * 12) }
        assertEquals(2, port.calls.size)
        run(14, 14) { moving(it, meters = 150) }
        assertEquals(listOf("speed:70", "incline:2", "speed:40", "incline:0"), port.calls)
        assertEquals(0, engine.status.segmentDone, "інший вид довжини — надлишок не переноситься")
    }

    @Test
    fun `a counter reset or a jump is not counted as progress`() {
        started()
        run(1, 5)
        run(6, 6) { moving(0) } // лічильник скинувся
        run(7, 7) { moving(1) }
        assertEquals(6, engine.status.segmentDone)
        run(8, 8) { moving(5000) }
        assertEquals(6, engine.status.segmentDone)
        assertEquals(emptyList(), port.calls)
    }

    @Test
    fun `a single glitched frame between good ones is not progress, a real reset is followed`() {
        started()
        run(1, 5)
        run(6, 6) { moving(it + 100, meters = it + 500) } // хибний кадр (BUG-24)
        run(7, 9)
        assertEquals(9, engine.status.segmentDone)
        assertEquals(emptyList(), port.calls)
        run(10, 10) { moving(0, meters = 0) } // новий лінк: лічильники з нуля
        run(11, 11) { moving(1, meters = 1) }
        assertEquals(1, engine.status.segmentIndex, "база перейшла на скинутий лічильник: 9 + 1 = межа 10 с")
        assertEquals(listOf("speed:80", "incline:3"), port.calls)
    }

    @Test
    fun `time and distance under STALE are credited after recovery, up to 120 s`() {
        started()
        run(1, 5)
        run(6, 10) { moving(5).copy(link = LinkStatus.STALE) } // кадри не оновлюються
        run(11, 11) { moving(9) } // +4 с за час без кадрів
        assertEquals(9, engine.status.segmentDone)
        run(12, 12) { moving(9).copy(link = LinkStatus.STALE) }
        run(13, 13) { moving(9 + 200) }
        assertEquals(9, engine.status.segmentDone, "більше 120 с — не рух, а скидання")
        assertEquals(emptyList(), port.calls)
    }

    @Test
    fun `resume returns the result of its own repeat`() {
        started()
        run(1, 9)
        port.result = 12
        run(10, 10) // невдала межа: lastResult = 12
        port.result = ProgramEngine.RESULT_OK
        run(11, 11) { moving(it, paused = true) }
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        port.result = 4
        assertEquals(4, engine.resume(), "код повтору, а не попередньої команди")
    }

    @Test
    fun `stale frames freeze the program and send nothing`() {
        started()
        run(1, 5)
        run(6, 30) { moving(it).copy(link = LinkStatus.STALE) }
        assertEquals(emptyList(), port.calls)
        assertEquals(ProgramPhase.RUNNING, engine.status.phase, "без зв'язку програма не завершується")
    }

    // ------------------------------------------------------------------ Ліміти

    @Test
    fun `profile limits clip every target, including the START and a zero limit`() {
        limits = ProfileLimits(maxSpeedTenthsKmh = 60, maxInclinePercent = 0)
        engine.onTelemetry(idle)
        engine.begin(simple)
        assertEquals(listOf("start:50/0"), port.calls)
        engine.onTelemetry(moving(0))
        port.calls.clear()
        run(1, 10)
        assertEquals(listOf("speed:60", "incline:0"), port.calls)
        assertEquals(60, engine.status.targetSpeedTenthsKmh)
        limits = ProfileLimits(maxSpeedTenthsKmh = 45, maxInclinePercent = null)
        run(11, 20)
        assertEquals(listOf("speed:60", "incline:0", "speed:40", "incline:0"), port.calls, "новий ліміт — з наступної межі")
    }

    // ------------------------------------------------------------------ Ручне втручання

    @Test
    fun `manual intervention pauses the program, the segment clock stops and only a human resumes`() {
        started()
        run(1, 5)
        run(6, 6) { moving(it, paused = true) } // кнопка + на клавіатурі
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        assertEquals(ProgramPause.MANUAL, engine.status.pause)
        run(7, 60) { moving(it, paused = true) }
        assertEquals(emptyList(), port.calls, "на паузі команд немає, межа сегмента не настає")
        assertEquals(5, engine.status.segmentDone)
        run(61, 70) { moving(it, paused = false) } // пауза знята не людиною в нашому UI — рушій сам не відновлюється
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        assertEquals(emptyList(), port.calls)

        engine.resume() // «Продовжити»
        assertEquals(listOf("speed:50", "incline:1"), port.calls, "цілі поточного сегмента — знову")
        run(71, 71) { moving(it, paused = true) } // запізнілий кадр зі старою паузою
        assertEquals(ProgramPhase.RUNNING, engine.status.phase)
        run(72, 74)
        assertEquals(9, engine.status.segmentDone, "рахунок іде від замороженого місця")
        run(75, 75)
        assertEquals(listOf("speed:50", "incline:1", "speed:80", "incline:3"), port.calls)
    }

    @Test
    fun `a pause after the resume grace is a new pause`() {
        started()
        run(1, 2)
        run(3, 3) { moving(it, paused = true) }
        engine.resume()
        port.calls.clear()
        run(4, 4) // кадр без паузи — грація скінчилась
        run(5, 5) { moving(it, paused = true) }
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        assertEquals(emptyList(), port.calls)
    }

    // ------------------------------------------------------------------ Утримання і рестарт сервісу

    @Test
    fun `service restart mid-program waits for a human, the hold is respected`() {
        started()
        run(1, 5)
        engine.onServiceLost()
        engine.onTelemetry(Telemetry.UNKNOWN)
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        assertEquals(ProgramPause.SERVICE, engine.status.pause)
        // Новий процес сервісу: автоматичного джерела немає, утримання (paused без джерела).
        run(6, 40) { moving(it, source = null, paused = true) }
        assertEquals(emptyList(), port.calls)
        assertEquals(5, engine.status.segmentDone)

        engine.resume()
        assertEquals(listOf("speed:50", "incline:1"), port.calls)
        run(41, 41) { moving(it, source = "program") }
        run(42, 46) { moving(it, source = "program") }
        assertEquals(listOf("speed:50", "incline:1", "speed:80", "incline:3"), port.calls)
    }

    @Test
    fun `a hold seen in the frames or in a refused command pauses the program`() {
        started()
        run(1, 3) { moving(it, source = null, paused = true) }
        assertEquals(ProgramPause.HOLD, engine.status.pause)
        assertEquals(emptyList(), port.calls)

        // Утримання не видно в кадрах, але сервіс відкинув команду з PAUSED.
        port.result = ProgramEngine.RESULT_PAUSED
        engine.resume()
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        assertEquals(ProgramPause.HOLD, engine.status.pause)
        port.calls.clear()
        run(4, 30) { moving(it, source = null) }
        assertEquals(emptyList(), port.calls)
    }

    @Test
    fun `a profile limit refusal pauses the program with an explanation instead of retrying`() {
        started()
        run(1, 9)
        port.result = ProgramEngine.RESULT_PROFILE_LIMIT
        run(10, 10)
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        assertEquals(ProgramPause.LIMIT, engine.status.pause)
        assertTrue(engine.status.message.orEmpty().contains("Ліміт профілю"))
        port.calls.clear()
        run(11, 30)
        assertEquals(emptyList(), port.calls, "без повторів, доки людина не натисне «Продовжити»")
    }

    @Test
    fun `a transient failure is retried at most once a second while running`() {
        started()
        run(1, 9)
        port.result = 12 // сервіс недоступний
        run(10, 10)
        assertEquals(listOf("speed:80", "incline:3"), port.calls)
        now += 300
        engine.onTelemetry(moving(10))
        assertEquals(2, port.calls.size)
        port.result = ProgramEngine.RESULT_OK
        run(11, 11)
        assertEquals(listOf("speed:80", "incline:3", "speed:80", "incline:3"), port.calls)
        run(12, 15)
        assertEquals(4, port.calls.size)
    }

    @Test
    fun `another app taking control ends the program without a command`() {
        started()
        run(1, 3)
        run(4, 4) { moving(it, source = "com.kinomap.app") }
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
        assertEquals(listOf("release"), port.calls)
        assertTrue(engine.status.message!!.contains("інший застосунок"))
    }

    // ------------------------------------------------------------------ Кінець без зупинки

    @Test
    fun `the end of a program releases control, keeps the cooldown speed and never stops the belt`() {
        started()
        run(1, 24)
        assertEquals(listOf("speed:80", "incline:3", "speed:40", "incline:0"), port.calls)
        run(25, 25)
        assertEquals(ProgramPhase.FINISHED, engine.status.phase)
        assertEquals(ProgramEngine.FINISHED_MESSAGE, engine.status.message)
        assertEquals("Програму завершено — натисніть Стоп", engine.status.message)
        assertEquals(listOf("speed:80", "incline:3", "speed:40", "incline:0", "release"), port.calls)
        run(26, 600, { moving(it, source = null, speed = 40) })
        assertEquals(ProgramPhase.FINISHED, engine.status.phase, "полотно їде, доки людина не натисне «Стоп»")
        assertEquals(5, port.calls.size, "після кінця — жодної команди")
        assertEquals(engine.status.program!!.estimatedSeconds, engine.status.elapsedEstimateSeconds)

        engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.BRAKING, speedTenthsKmh = 30))
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
        assertNull(engine.status.message)
        assertEquals(5, port.calls.size, "повторного release немає")
    }

    @Test
    fun `a human stop mid-program ends it, releases control and sends nothing`() {
        started()
        run(1, 5)
        engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.BRAKING, speedTenthsKmh = 40, automaticSource = "program"))
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
        assertEquals("Програму зупинено", engine.status.message)
        assertEquals(listOf("release"), port.calls)
    }

    @Test
    fun `cancel by a human releases control and leaves the belt as it is`() {
        started()
        run(1, 5)
        engine.cancel()
        assertEquals(ProgramPhase.IDLE, engine.status.phase)
        assertEquals(listOf("release"), port.calls)
        run(6, 60)
        assertEquals(listOf("release"), port.calls)
    }

    /** Порт рушія не має жодного шляху до зупинки, і код рушія її не згадує. */
    @Test
    fun `the program engine has no way to stop the belt`() {
        val names = ProgramPort::class.java.methods.map { it.name }
        assertTrue(names.none { it.contains("stop", ignoreCase = true) || it.contains("pause", ignoreCase = true) }, names.toString())
        assertEquals(setOf("start", "setSpeed", "setIncline", "release"), ProgramPort::class.java.declaredMethods.map { it.name }.toSet())
        val engineNames = ProgramEngine::class.java.declaredMethods.map { it.name }
        assertTrue(engineNames.none { it.contains("stop", ignoreCase = true) }, engineNames.toString())
        val dir = File("src/main/kotlin/io/github/lakie/treadmill/console")
        for (name in listOf("ProgramEngine.kt", "Programs.kt")) {
            val code = File(dir, name).readText()
                .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
                .lines().joinToString("\n") { it.substringBefore("//") }
            assertTrue(!Regex("""(?i)stop""").containsMatchIn(code.replace(Regex(""""[^"]*""""), "")), "$name згадує stop у коді")
            assertTrue(!code.contains("TreadmillPort") && !code.contains("ConsoleController("), "$name не користується портом людини")
        }
    }

    @Test
    fun `a program trace survives encoding and only an active program leaves one`() {
        assertNull(ProgramTrace.of(engine.status))
        started()
        run(1, 12)
        val trace = ProgramTrace.of(engine.status)!!
        assertEquals(ProgramTrace("t", 1, 2), trace)
        assertEquals(trace, ProgramTrace.decode(trace.encode()))
        assertNull(ProgramTrace.decode("t|x|1"))
        assertNull(ProgramTrace.decode(null))
        run(13, 25)
        assertEquals(ProgramPhase.FINISHED, engine.status.phase)
        assertNull(ProgramTrace.of(engine.status), "завершена програма сліду не лишає")
    }

    @Test
    fun `after a process restart the interrupted notice shows while the belt moves and never restarts the program`() {
        val notice = InterruptedProgramNotice(ProgramTrace("t", 1, 2))
        notice.onTelemetry(Telemetry.UNKNOWN, engine.status)
        assertTrue(!notice.visible)
        notice.onTelemetry(moving(40, source = null), engine.status)
        assertTrue(notice.visible)
        notice.onTelemetry(moving(41, source = null).copy(link = LinkStatus.STALE), engine.status)
        assertTrue(!notice.visible)
        notice.onTelemetry(moving(42, source = null), engine.status)
        assertTrue(notice.visible)
        notice.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.BRAKING), engine.status)
        assertTrue(!notice.visible)
        notice.onTelemetry(moving(1, source = null), engine.status)
        assertTrue(!notice.visible, "після зупинки банер не повертається")
        assertEquals(emptyList(), port.calls)

        val none = InterruptedProgramNotice(null)
        none.onTelemetry(moving(5, source = null), engine.status)
        assertTrue(!none.visible)
    }

    // ------------------------------------------------------------------ Мутації

    /**
     * Випадкові кадри й дії людини: команди лише після [ProgramEngine.begin] і лише в RUNNING
     * (межа сегмента, повтор, «Продовжити»); START — тільки з begin; цілі — в межах лімітів;
     * після кінця програми — тиша.
     */
    @Test
    fun `random frames and human actions keep the engine within its rules`() {
        repeat(40) { seed ->
            val r = Random(seed)
            val p = RecordingPort()
            var clock = 0L
            val lim = ProfileLimits(listOf(null, 40, 70).random(r), listOf(null, 0, 3).random(r))
            val e = ProgramEngine(p, { lim }, { clock })
            var elapsed = 0
            var meters = 0
            repeat(1500) { step ->
                clock += r.nextLong(100, 1500)
                val before = e.status.phase
                val callsBefore = p.calls.size
                var action = "frame"
                when (r.nextInt(40)) {
                    0 -> action = "begin".also { e.begin(BuiltInPrograms.ALL.random(r)) }
                    1 -> action = "resume".also { e.resume() }
                    2 -> action = "cancel".also { e.cancel() }
                    3 -> action = "lost".also { e.onServiceLost() }
                    else -> {
                        if (r.nextInt(3) > 0) {
                            elapsed += r.nextInt(0, 30)
                            meters += r.nextInt(0, 60)
                        }
                        val belt = if (r.nextInt(5) == 0) Belt.entries.random(r) else Belt.MOVING
                        e.onTelemetry(
                            Telemetry(
                                if (r.nextInt(8) == 0) LinkStatus.entries.random(r) else LinkStatus.CONNECTED, belt,
                                speedTenthsKmh = r.nextInt(0, 120), elapsedSeconds = elapsed, distanceMeters = meters,
                                automaticSource = listOf("program", "program", null, "com.kinomap").random(r),
                                automaticPaused = r.nextInt(6) == 0,
                            ),
                        )
                    }
                }
                val fresh = p.calls.drop(callsBefore).filter { it != "release" }
                if (fresh.isEmpty()) return@repeat
                val where = "сценарій $seed, крок $step, дія $action, фаза $before: $fresh"
                if (fresh.any { it.startsWith("start") }) assertEquals("begin", action, where)
                assertTrue(before != ProgramPhase.FINISHED || action == "begin", where)
                assertTrue(before != ProgramPhase.PAUSED || action == "resume" || action == "begin", where)
                if (action == "frame") assertEquals(ProgramPhase.RUNNING, before, where)
                fresh.forEach { c ->
                    val v = c.substringAfter(':').substringBefore('/').toInt()
                    if (c.startsWith("speed") || c.startsWith("start")) lim.maxSpeedTenthsKmh?.let { assertTrue(v <= it, where) }
                    if (c.startsWith("incline")) lim.maxInclinePercent?.let { assertTrue(v <= it, where) }
                }
            }
            assertTrue(p.calls.none { it.contains(":-") })
        }
    }

    private fun randomTelemetry(r: Random) = Telemetry(
        LinkStatus.entries.random(r), Belt.entries.random(r), r.nextBoolean(), r.nextInt(0, 200), r.nextInt(0, 15),
        r.nextInt(0, 4000), r.nextInt(0, 9000), automaticSource = listOf(null, "program", "com.kinomap").random(r),
        automaticPaused = r.nextBoolean(),
    )
}
