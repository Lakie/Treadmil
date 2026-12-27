package io.github.lakie.treadmill.console

import org.junit.jupiter.api.Disabled
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 3: машина екранів, запис тренування, профілі й ліміти, контролер дій людини,
 * інваріант «UI не шле STOP сам». Тести з `@Disabled("BUG-…")` падають на b48b47a; опис — у звіті.
 */
class QaConsoleTest {
    private fun t(belt: Belt, speed: Int = 0, sec: Int = 0, dist: Int = 0, kcal: Int = 0, event: Int = 0, hr: Int = 0, incline: Int = 0, key: Boolean = false, link: LinkStatus = LinkStatus.CONNECTED, auto: String? = null) =
        Telemetry(link, belt, true, speed, incline, sec, dist, hr, kcal, event, automaticSource = auto, keyRemovedSinceIdle = key)

    /** Порт, що поводиться як лінк: обрізає швидкість лімітом і показує її в телеметрії. */
    private class ClampingPort(var maxSpeed: Int) : TreadmillPort {
        val calls = ArrayList<String>()
        var speed = 0
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0.also { calls += "start" }
        override fun stop(): Int = 0.also { calls += "stop" }
        override fun setSpeed(speedTenthsKmh: Int): Int = 0.also {
            calls += "speed:$speedTenthsKmh"
            speed = speedTenthsKmh.coerceIn(10, maxSpeed)
        }
        override fun setIncline(inclinePercent: Int): Int = 0.also { calls += "incline:$inclinePercent" }
    }

    // ------------------------------------------------------------------ Контролер і ліміти

    /**
     * BUG-21 (minor, UX): `+` на межі ліміту профілю. Лінк обрізає 61 → 60, але контролер пам'ятає
     * «запитану» 61 і протягом 2 с рахує далі від неї: 5 швидких `+` → запитано 65, а `−` після
     * цього просить 64 — швидкість не зменшується, людина тисне `−` ще й ще. Очікування: `−` одразу
     * після впирання в ліміт зменшує швидкість (59).
     */
    @Test
    fun `BUG-21 minus right after hitting the profile limit with plus slows the belt down`() {
        var now = 0L
        val port = ClampingPort(maxSpeed = 60)
        val c = ConsoleController(port) { now }
        port.speed = 60
        repeat(5) {
            c.onTelemetry(t(Belt.MOVING, port.speed))
            c.speedStep(1)
            now += 300
        }
        c.onTelemetry(t(Belt.MOVING, port.speed))
        c.speedStep(-1)
        assertEquals("speed:59", port.calls.last())
    }

    @Test
    fun `plus and minus never ask for a negative speed or incline and never send STOP`() {
        val port = ClampingPort(maxSpeed = 220)
        val c = ConsoleController(port) { 0L }
        c.onTelemetry(t(Belt.MOVING, 0))
        repeat(30) { c.speedStep(-1); c.inclineStep(-1) }
        assertTrue(port.calls.none { it == "stop" || it.contains(":-") }, port.calls.toString())
    }

    @Test
    fun `quick start presets pass speed and incline to start, a missing preset starts with zeros`() {
        val calls = ArrayList<String>()
        val port = object : TreadmillPort {
            override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0.also { calls += "start:$targetSpeedTenthsKmh:$targetInclinePercent" }
            override fun stop(): Int = 0.also { calls += "stop" }
            override fun setSpeed(speedTenthsKmh: Int): Int = 0
            override fun setIncline(inclinePercent: Int): Int = 0
        }
        val c = ConsoleController(port)
        c.start(QuickStart.DEFAULTS[1])
        c.start()
        assertEquals(listOf("start:50:6", "start:0:0"), calls)
    }

    @Test
    fun `profile limits follow the selected profile, deleting it falls back to the next profile, guest has no limits`() {
        val store = MemoryProfileStore()
        val pm = ProfileManager(store)
        val kid = pm.save(Profile(0, "  Дитина ", maxSpeedTenthsKmh = 40, maxInclinePercent = 0))
        val adult = pm.save(Profile(0, "Дорослий"))
        pm.select(kid)
        assertEquals("Дитина", pm.current().name)
        assertEquals(ProfileLimits(40, 0), pm.limits())
        pm.delete(kid)
        assertEquals(adult, pm.current().id)
        assertEquals(ProfileLimits(null, null), pm.limits())
        pm.select(Profile.GUEST_ID)
        assertTrue(pm.current().isGuest)
        assertEquals(false, HistoryPolicy.shouldSave(pm.current(), WorkoutSummary(0, 600, 1000, 50, 60, null, null, 0, List(5) { 0 }, emptyList(), false)))
    }

    // ------------------------------------------------------------------ Запис тренування

    @Test
    fun `console restarted in the middle of a run - the session starts from the treadmill counters`() {
        var wall = 1_000_000L
        val rec = SessionRecorder { wall }
        assertNull(rec.onTelemetry(t(Belt.MOVING, 60, sec = 600, dist = 1000, kcal = 40)))
        for (s in 601..660) {
            wall += 1_000
            rec.onTelemetry(t(Belt.MOVING, 60, sec = s, dist = 1000 + (s - 600) * 60 / 36, kcal = 40 + (s - 600) / 10))
        }
        rec.onTelemetry(t(Belt.BRAKING, 30, sec = 660, dist = 1100, event = Telemetry.EVENT_BRAKING))
        val s = assertNotNull(rec.onTelemetry(t(Belt.IDLE, event = Telemetry.EVENT_STOP)))
        assertEquals(660, s.durationSeconds)
        assertEquals(1100, s.distanceMeters)
        assertEquals(46, s.caloriesKcal)
        assertEquals(1_000_000L - 600_000L, s.startedAtMillis)
    }

    @Test
    fun `LOST and frames without status are ignored, STALE frames are recorded, the session ends only on IDLE`() {
        val rec = SessionRecorder { 0L }
        rec.onTelemetry(t(Belt.MOVING, 60, sec = 1, dist = 1))
        assertNull(rec.onTelemetry(Telemetry.UNKNOWN))
        assertNull(rec.onTelemetry(t(Belt.IDLE, link = LinkStatus.LOST)))
        assertTrue(rec.isActive)
        assertNull(rec.onTelemetry(t(Belt.UNKNOWN, link = LinkStatus.STALE)))
        assertNull(rec.onTelemetry(t(Belt.MOVING, 60, sec = 90, dist = 150, link = LinkStatus.STALE)))
        val s = assertNotNull(rec.onTelemetry(t(Belt.IDLE)))
        assertEquals(90, s.durationSeconds)
        assertTrue(s.worthSaving)
    }

    @Test
    fun `key removed during the run marks the session, the key screen shows it as saved`() {
        val rec = SessionRecorder { 0L }
        val m = ScreenMachine()
        fun feed(x: Telemetry) = m.onTelemetry(x, rec.onTelemetry(x))
        feed(t(Belt.IDLE))
        for (s in 1..120) feed(t(Belt.MOVING, 60, s, s * 60 / 36))
        feed(t(Belt.BRAKING, 50, 120, 200, event = Telemetry.EVENT_KEY_REMOVED, key = true))
        feed(t(Belt.IDLE, event = Telemetry.EVENT_KEY_REMOVED, key = true))
        val sc = m.screen()
        assertEquals(Layer.KEY_OUT, sc.layer)
        assertEquals(true, sc.keyOutSummary?.endedByKey)
        assertNull(sc.summary, "підсумок не перекриває ключ")
    }

    /**
     * BUG-22 (trivial): коментар `MAX_GAP_SECONDS` каже «пропуск довший за 5 с у набір висоти не
     * рахуємо», а код додає 5 с підйому (`coerceIn(0, 5)`). Після хвилинного розриву зв'язку на
     * 10 км/год і 15 % набір висоти завищено на ~2 м.
     */
    @Test
    fun `BUG-22 a gap longer than 5 s adds no elevation`() {
        val rec = SessionRecorder { 0L }
        rec.onTelemetry(t(Belt.MOVING, 100, sec = 10, incline = 15))
        rec.onTelemetry(t(Belt.MOVING, 100, sec = 70, incline = 15))
        assertEquals(0, rec.liveElevationMeters())
    }

    // ------------------------------------------------------------------ Машина екранів

    @Test
    fun `the stop's own tail of 02 events never closes the summary, a later press does`() {
        val m = ScreenMachine()
        val rec = SessionRecorder { 0L }
        fun feed(x: Telemetry) = m.onTelemetry(x, rec.onTelemetry(x))
        for (s in 1..120) feed(t(Belt.MOVING, 60, s, s * 60 / 36))
        feed(t(Belt.BRAKING, 40, 120, 200, event = Telemetry.EVENT_BRAKING))
        // Хвіст: 02 то з'являється, то зникає (кадри з різним b5) протягом ~1 с.
        repeat(4) {
            feed(t(Belt.IDLE, event = Telemetry.EVENT_STOP))
            feed(t(Belt.IDLE))
        }
        assertEquals(Layer.SUMMARY, m.screen().layer)
        repeat(10) { feed(t(Belt.IDLE)) }
        feed(t(Belt.IDLE, event = Telemetry.EVENT_STOP))
        assertEquals(Layer.NONE, m.screen().layer)
        assertEquals(Page.HOME, m.screen().page)
    }

    @Test
    fun `a new countdown clears the old summary and the key screen once the key is back`() {
        val m = ScreenMachine()
        m.onTelemetry(t(Belt.IDLE, event = Telemetry.EVENT_KEY_REMOVED, key = true))
        assertEquals(Layer.KEY_OUT, m.screen().layer)
        m.onTelemetry(t(Belt.COUNTDOWN, 3, key = true))
        assertEquals(Layer.KEY_OUT, m.screen().layer, "ключ ще вийнятий — екран лишається")
        m.onTelemetry(t(Belt.COUNTDOWN, 2, event = Telemetry.EVENT_START))
        assertEquals(Layer.COUNTDOWN, m.screen().layer)
    }

    @Test
    fun `random frames never leave an external banner outside the countdown nor a summary during a run`() {
        repeat(30) { seed ->
            val r = Random(seed)
            val m = ScreenMachine()
            val rec = SessionRecorder { 0L }
            repeat(500) {
                val x = t(
                    Belt.entries.random(r), r.nextInt(0, 120), r.nextInt(0, 4000), r.nextInt(0, 9000),
                    event = listOf(0, 1, 2, 5, 0x63).random(r), key = r.nextInt(10) == 0,
                    link = LinkStatus.entries.random(r), auto = listOf(null, "program", "com.kinomap.app").random(r),
                )
                m.onTelemetry(x, rec.onTelemetry(x))
                val sc = m.screen()
                if (sc.externalStartBy != null) assertEquals(Belt.COUNTDOWN, x.belt)
                if (sc.layer == Layer.COUNTDOWN) assertEquals(Belt.COUNTDOWN, x.belt)
                if (x.belt == Belt.MOVING && x.link == LinkStatus.CONNECTED && sc.layer != Layer.KEY_OUT) assertNull(sc.summary, "сценарій $seed")
            }
        }
    }

    @Test
    fun `a LOST frame in the middle of the workout keeps the workout with the stale banner, whatever belt it carries`() {
        val m = ScreenMachine()
        for (s in 1..30) m.onTelemetry(t(Belt.MOVING, 60, s, s))
        m.onTelemetry(t(Belt.IDLE, link = LinkStatus.LOST))
        val sc = m.screen()
        assertTrue(sc.staleBanner)
        assertEquals(Layer.NONE, sc.layer, "не «Немає зв'язку» на весь екран посеред тренування")
    }

    @Test
    fun `a slow long walk is saved even under 100 m, a fast short sprint is saved even under a minute`() {
        fun summary(sec: Int, m: Int) = WorkoutSummary(0, sec, m, 0, 0, null, null, 0, List(5) { 0 }, emptyList(), false)
        assertTrue(summary(90, 50).worthSaving)
        assertTrue(summary(40, 150).worthSaving)
        assertEquals(false, summary(59, 99).worthSaving)
    }

    // ------------------------------------------------------------------ Тонка панель

    /**
     * BUG-20 (minor, безпека): головна кнопка тонкої панелі вирішує «Стоп чи Старт» за телеметрією
     * в момент дотику (`PanelService.primary()`), а напис — за попереднім кадром відмальовки. На
     * першому ж кадрі IDLE після гальмування кнопка стає «Старт»: повторний нервовий дотик «Стоп»
     * (на 1 км/год гальмування ~1 с) або дотик у момент перемальовки шле START — полотно рушить
     * через відлік. Очікування: «Старт» з'являється не раніше ніж через ~2 с спокою після
     * гальмування, а дотик виконує дію, яка була на кнопці.
     */
    @Test
    fun `BUG-20 the panel keeps Stop on the first idle frame right after braking`() {
        PanelLogic.model(t(Belt.BRAKING, 10, event = Telemetry.EVENT_BRAKING))
        assertEquals(PanelPrimary.STOP, PanelLogic.model(t(Belt.IDLE, event = Telemetry.EVENT_STOP)).primary)
    }

    // ------------------------------------------------------------------ Місця виклику STOP

    /**
     * BUG-19 (minor, слабкий тест; виправлено в 3998cb6 — `HumanTap` і маркер `// STOP-ALLOWED:`).
     * Що лишилось поза `UiStopCallSitesTest` (мутанти на 3998cb6 виживають):
     * - `HumanTap` можна зберегти в полі й «відтворити» з не-override `Shell.onStop()` — маркер і
     *   кількість у файлі ті самі, а друга перевірка дивиться лише `override fun on…`;
     * - виклик з назвою в зворотних лапках `` s.`stop`(t) `` регулярку оминає.
     * Цей тест суворіший: виклик STOP — лише в лямбді `onHumanTap { tap -> … }` того ж рядка або в
     * двох функціях, що приймають `HumanTap` параметром; `HumanTap` не зберігається в полях.
     */
    @Test
    fun `every stop call sits inside a human tap lambda and a HumanTap is never stored`() {
        val root = File("../app/src/main/kotlin/io/github/lakie/treadmill/app")
        assertTrue(root.isDirectory)
        val use = Regex("""(::\s*`?stop\b)|(\b`?stop`?\s*\()""")
        val bad = ArrayList<String>()
        var calls = 0
        root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { f ->
            val rel = f.relativeTo(root).invariantSeparatorsPath
            f.readLines().forEachIndexed { n, raw ->
                val line = raw.trim()
                if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
                val code = line.substringBefore("// ")
                if (Regex("""\b(var|val)\s+\w+\s*:\s*HumanTap""").containsMatchIn(code) || Regex("""=\s*tap\b""").containsMatchIn(code)) {
                    bad += "$rel:${n + 1}: HumanTap збережено: $line"
                }
                if (!use.containsMatchIn(code)) return@forEachIndexed
                calls++
                val ok = when {
                    rel == "service/TreadmillService.kt" -> code.startsWith("override fun stop(token: Long)")
                    rel == "console/ConsoleRuntime.kt" -> code.startsWith("fun stop(tap: HumanTap): Int = call { s, t -> s.stop(t) }")
                    Regex("""onHumanTap \{ tap -> [^}]*\brt\.stop\(tap\)""").containsMatchIn(code) -> true
                    rel == "panel/PanelService.kt" -> code.startsWith("if (m.primary == PanelPrimary.STOP) rt.stop(tap)") &&
                        f.readLines().take(n).last { it.contains("fun ") }.trim() == "private fun primary(tap: HumanTap) {"
                    else -> false
                }
                if (!ok) bad += "$rel:${n + 1}: $line"
            }
        }
        assertEquals(emptyList(), bad)
        assertTrue(calls >= 6, "знайдено лише $calls викликів — сканер зламався?")
    }

    @Test
    fun `panel primary is reached only from the panel button tap`() {
        val panel = File("../app/src/main/kotlin/io/github/lakie/treadmill/app/panel/PanelService.kt").readLines()
        val calls = panel.filter { Regex("""\bprimary\(""").containsMatchIn(it) && !it.contains("fun primary") }
        assertEquals(1, calls.size, calls.toString())
        assertTrue(Regex("""onHumanTap \{ tap -> primary\(tap\) \}""").containsMatchIn(calls.single()), calls.single())
    }

    /**
     * `TreadmillPort.stop()` з дефолтом «не дозволено» лишився для сумісності: перевіряємо, що він
     * не веде до доріжки — порт консолі в `:app` його не перевизначає, а код `:console-core`
     * його не викликає.
     */
    @Test
    fun `the compatibility TreadmillPort stop is never overridden in the app and never called by the console core`() {
        val port = object : TreadmillPort {
            override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int) = 0
            override fun setSpeed(speedTenthsKmh: Int) = 0
            override fun setIncline(inclinePercent: Int) = 0
        }
        assertEquals(TreadmillPort.NOT_ALLOWED, port.stop())
        val runtime = File("../app/src/main/kotlin/io/github/lakie/treadmill/app/console/ConsoleRuntime.kt").readText()
        assertTrue(!Regex("""override\s+fun\s+`?stop`?\s*\(\s*\)""").containsMatchIn(runtime), "порт консолі перевизначив stop()")
        val core = File("src/main/kotlin/io/github/lakie/treadmill/console").walkTopDown().filter { it.isFile }
            .flatMap { f -> f.readLines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("//") }.map { f.name to it } }
            .filter { (_, l) -> Regex("""\.\s*`?stop`?\s*\(""").containsMatchIn(l) }.toList()
        assertEquals(emptyList(), core)
    }

    // ------------------------------------------------------------------ Події broadcast (етап 5)

    @Test
    fun `event detector - random frames give each event once per transition, link loss only after the link was seen, workouts alternate`() {
        repeat(40) { seed ->
            val r = Random(seed)
            val d = ConsoleEventDetector()
            var seen = false
            var lostSent = false
            var keyArmed = true
            var lastWorkout: ConsoleEvent? = null
            var active = false
            repeat(2_000) {
                val link = listOf(LinkStatus.CONNECTED, LinkStatus.CONNECTED, LinkStatus.STALE, LinkStatus.LOST).random(r)
                val flag = r.nextInt(6) == 0
                val ev = listOf(0, 0, 0, 1, 2, 5, 0x63).random(r)
                if (r.nextInt(30) == 0) active = !active
                val t = t(Belt.entries.random(r), event = ev, key = flag, link = link)
                val out = d.onFrame(t, active)
                assertEquals(out.size, out.toSet().size)
                if (ConsoleEvent.LINK_LOST in out) {
                    assertTrue(seen && !lostSent && link == LinkStatus.LOST, "сценарій $seed")
                }
                if (link == LinkStatus.LOST) lostSent = lostSent || seen else { seen = true; lostSent = false }
                if (link != LinkStatus.LOST) {
                    val key = flag || ev == Telemetry.EVENT_KEY_REMOVED
                    assertEquals(key && keyArmed, ConsoleEvent.KEY_REMOVED in out, "сценарій $seed")
                    keyArmed = !key
                } else assertTrue(ConsoleEvent.KEY_REMOVED !in out)
                out.filter { it == ConsoleEvent.WORKOUT_STARTED || it == ConsoleEvent.WORKOUT_ENDED }.forEach {
                    assertTrue(it != lastWorkout, "сценарій $seed: $it двічі поспіль")
                    if (lastWorkout == null) assertEquals(ConsoleEvent.WORKOUT_STARTED, it)
                    lastWorkout = it
                }
            }
        }
    }
}
