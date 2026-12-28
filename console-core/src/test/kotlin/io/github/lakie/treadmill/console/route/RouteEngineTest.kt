package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.route.RouteFixtures.hill
import io.github.lakie.treadmill.console.route.RouteFixtures.profile
import io.github.lakie.treadmill.console.route.RouteFixtures.track
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteEngineTest {
    private class Port : RouteInclinePort {
        val calls = ArrayList<String>()
        var result = ProgramEngine.RESULT_OK
        override fun setIncline(inclinePercent: Int): Int = result.also { calls += "incline:$inclinePercent" }
        override fun release() {
            calls += "release"
        }

        fun inclines() = calls.filter { it.startsWith("incline:") }.map { it.substringAfter(':').toInt() }
    }

    private var now = 1_000_000L
    private var limits = ProfileLimits(null, null)
    private val port = Port()
    private val engine = RouteEngine(port, { limits }, { now })

    /** Стан доріжки, яким його бачить консоль: фізичний нахил — останній прийнятий (доріжка виконує). */
    private var incline = 0
    private var speed = 50
    private var session = 0
    private var paused = false
    private var source: String? = null

    private fun frame(belt: Belt = Belt.MOVING) = Telemetry(
        LinkStatus.CONNECTED, belt, speedTenthsKmh = speed, inclinePercent = incline,
        automaticSource = source, automaticPaused = paused,
    )

    /** Кадри щосекунди, [mps] — швидкість полотна; доріжка виконує прийняту команду нахилу. */
    private fun run(seconds: Int, mps: Double = speed / 36.0) {
        var carry = 0.0
        repeat(seconds) {
            now += 1_000
            carry += mps
            val d = carry.toInt()
            carry -= d
            session += d
            val before = port.calls.size
            engine.onTelemetry(frame(), session)
            val sent = port.calls.drop(before).filter { it.startsWith("incline:") }
            if (sent.isNotEmpty() && port.result == ProgramEngine.RESULT_OK) {
                incline = sent.last().substringAfter(':').toInt()
                source = "program"
            }
        }
    }

    private val climb = profile(track(3_000.0, elevation = hill(8.0, upM = 600.0, total = 3_000.0)))

    private fun begin(p: RouteProfile = climb, at: Double = 0.0): Int {
        engine.onTelemetry(frame(), session)
        return engine.begin("route:test", "Тест", p, startAtMeters = at)
    }

    @Test
    fun `begin sends nothing - on a stopped belt it waits for the human to start it`() {
        engine.onTelemetry(frame(Belt.IDLE), 0)
        assertEquals(ProgramEngine.RESULT_OK, engine.begin("route:test", "Тест", climb))
        assertEquals(RoutePhase.ARMED, engine.status.phase)
        repeat(30) {
            now += 1_000
            engine.onTelemetry(frame(Belt.IDLE), 0)
        }
        engine.onTelemetry(frame(Belt.COUNTDOWN), 0)
        assertEquals(emptyList(), port.calls, "жодної команди до руху")
        engine.onTelemetry(frame(), 0)
        assertEquals(RoutePhase.RUNNING, engine.status.phase)
    }

    @Test
    fun `armed route gives up if the belt never moves`() {
        engine.onTelemetry(frame(Belt.IDLE), 0)
        engine.begin("route:test", "Тест", climb)
        now += RouteInclinePolicy().armTimeoutMs + 1
        engine.onTelemetry(frame(Belt.IDLE), 0)
        assertEquals(RoutePhase.IDLE, engine.status.phase)
        assertTrue(port.calls.none { it.startsWith("incline") })
    }

    @Test
    fun `no link - no route`() {
        engine.onTelemetry(Telemetry.UNKNOWN, 0)
        assertEquals(ProgramEngine.RESULT_NO_LINK, engine.begin("route:test", "Тест", climb))
    }

    @Test
    fun `incline follows the climb at most 1 percent per 2 seconds, then back to 0 on the descent`() {
        begin()
        run(1_400, mps = 2.5)
        val seq = port.inclines()
        assertEquals(8, seq.maxOrNull())
        seq.zipWithNext().forEach { (a, b) -> assertTrue(abs(b - a) <= 1, "крок $a → $b") }
        assertEquals(0, seq.last(), "спуск і рівнина — 0 %")
        // Не частіше кроку плавності.
        val times = ArrayList<Long>()
        val e2 = RouteEngine(object : RouteInclinePort {
            override fun setIncline(inclinePercent: Int): Int = ProgramEngine.RESULT_OK.also { times += now }
            override fun release() = Unit
        }, { limits }, { now })
        incline = 0
        session = 0
        e2.onTelemetry(frame(), 0)
        e2.begin("r", "r", climb, startAtMeters = 300.0)
        repeat(30) {
            now += 500
            e2.onTelemetry(frame(), session)
        }
        times.zipWithNext().forEach { (a, b) -> assertTrue(b - a >= 2_000, "інтервал ${b - a} мс") }
        assertTrue(times.size >= 5)
    }

    @Test
    fun `profile limit caps the incline and the clipped distance is counted`() {
        limits = ProfileLimits(null, 4)
        begin()
        run(250, mps = 2.5) // 625 м — посеред підйому 8 %
        assertEquals(4, port.inclines().maxOrNull())
        val s = engine.status
        assertTrue(s.clipped(), "нахил маршруту вищий за ліміт")
        assertTrue(s.clippedMeters in 300.0..450.0, "обрізано ${s.clippedMeters} м")
        assertEquals(4, s.targetIncline)
        assertEquals(8, s.routeIncline)
    }

    private fun RouteStatus.clipped() = clippedNow || clippedMeters > 0

    @Test
    fun `starts from the actual incline of the treadmill, never jumps`() {
        incline = 6
        begin(at = 1_500.0) // на рівнині: ціль 0
        run(20)
        assertEquals(listOf(5, 4, 3, 2, 1, 0), port.inclines().take(6))
    }

    @Test
    fun `a manual incline change pauses incline control, distance keeps counting, resume continues from the actual incline`() {
        begin()
        run(160, mps = 2.5) // 400 м — на підйомі
        val before = port.inclines().size
        paused = true
        incline = 2 // людина опустила
        run(1)
        assertEquals(RoutePhase.PAUSED, engine.status.phase)
        assertEquals(RoutePause.MANUAL, engine.status.pause)
        val d = engine.status.distanceMeters
        run(40, mps = 2.5)
        assertEquals(before, port.inclines().size, "на паузі команд немає")
        assertTrue(engine.status.distanceMeters > d + 90, "дистанція (і відео) йде далі")

        paused = false
        assertEquals(ProgramEngine.RESULT_OK, engine.resume())
        assertEquals(3, port.inclines().last(), "від фактичних 2 % — крок угору")
        assertEquals(RoutePhase.RUNNING, engine.status.phase)
    }

    @Test
    fun `a speed change by the human is not a pause - the route never sends speed`() {
        begin()
        run(100)
        speed = 90
        run(100)
        speed = 30
        run(100)
        assertEquals(RoutePhase.RUNNING, engine.status.phase)
        assertTrue(port.calls.all { it.startsWith("incline:") }, "лише нахил: ${port.calls.toSet()}")
    }

    @Test
    fun `hold after a new link pauses as HOLD`() {
        begin()
        run(10)
        source = null
        paused = true
        run(1)
        assertEquals(RoutePause.HOLD, engine.status.pause)
    }

    @Test
    fun `profile limit result pauses without retries`() {
        begin(at = 250.0)
        port.result = ProgramEngine.RESULT_PROFILE_LIMIT
        run(10)
        assertEquals(RoutePause.LIMIT, engine.status.pause)
        assertEquals(1, port.inclines().size)
    }

    @Test
    fun `transient failures are retried every second`() {
        begin(at = 250.0)
        port.result = ProgramEngine.RESULT_NO_LINK
        run(3)
        assertEquals(3, port.inclines().size)
        assertEquals(RoutePhase.RUNNING, engine.status.phase)
    }

    @Test
    fun `another app taking over ends route control`() {
        begin(at = 250.0)
        run(5)
        source = "com.kinomap"
        run(1)
        assertEquals(RoutePhase.IDLE, engine.status.phase)
        assertTrue(engine.status.message!!.contains("інший застосунок"))
        assertEquals("release", port.calls.last())
    }

    @Test
    fun `end of route - control released, belt keeps going, nothing else is sent`() {
        val short = profile(track(300.0, elevation = { 100 + it * 0.03 }))
        begin(short)
        run(200, mps = 2.5)
        assertEquals(RoutePhase.FINISHED, engine.status.phase)
        assertEquals(300.0, engine.status.distanceMeters, 1.0)
        assertEquals(RouteEngine.FINISHED_MESSAGE, engine.status.message)
        val n = port.calls.size
        assertEquals("release", port.calls.last())
        run(100)
        assertEquals(n, port.calls.size, "після кінця — тиша")
    }

    @Test
    fun `cooldown after the end brings the incline down to 0 smoothly, then lets go`() {
        val short = profile(track(300.0, elevation = { 100 + it * 0.05 }))
        begin(short)
        run(200, mps = 2.5)
        val top = incline
        assertTrue(top >= 4, "${port.calls}")
        val before = port.inclines().size
        engine.cooldown()
        assertEquals(RoutePhase.COOLDOWN, engine.status.phase)
        run(20)
        val down = port.inclines().drop(before)
        assertEquals((top - 1 downTo 0).toList(), down)
        assertEquals(RoutePhase.FINISHED, engine.status.phase)
        assertEquals("release", port.calls.last())
    }

    @Test
    fun `belt stopped by the human ends the route and remembers where`() {
        begin()
        run(100, mps = 2.5)
        engine.onTelemetry(frame(Belt.BRAKING), session)
        assertEquals(RoutePhase.IDLE, engine.status.phase)
        val (id, at) = assertNotNull(engine.stoppedAt)
        assertEquals("route:test", id)
        assertEquals(250.0, at, 5.0)
        assertTrue(engine.status.message!!.startsWith("Маршрут зупинено"))
        // «Продовжити маршрут» — з того місця.
        incline = 0
        engine.onTelemetry(frame(), session)
        engine.begin("route:test", "Тест", climb, startAtMeters = at)
        assertEquals(at, engine.status.distanceMeters, 0.01)
        assertNull(engine.stoppedAt)
    }

    @Test
    fun `a corrupt distance jump does not throw the route to its end`() {
        begin()
        run(10)
        session += 20_000
        run(1)
        assertTrue(engine.status.distanceMeters < 100, "дистанція ${engine.status.distanceMeters}")
        assertEquals(RoutePhase.RUNNING, engine.status.phase)
    }

    @Test
    fun `hysteresis - a grade wobbling around x,5 does not flap the incline`() {
        val wobble = profile(track(3_000.0, elevation = { 100 + it * 0.035 + kotlin.math.sin(it / 40) * 0.08 })) // нахил 3,5 ± 0,2 %
        begin(wobble)
        run(1_000, mps = 2.5)
        val seq = port.inclines()
        val flips = seq.zipWithNext().count { (a, b) -> a != b }
        assertTrue(flips <= 4, "нахил смикається: $seq")
    }

    @Test
    fun `route without elevation tracks distance but never touches the treadmill`() {
        val flat = profile(track(1_000.0, elevation = null))
        begin(flat)
        assertFalse(engine.status.inclineControl)
        run(400, mps = 3.0)
        assertTrue(port.calls.isEmpty(), "${port.calls}")
        assertEquals(RoutePhase.FINISHED, engine.status.phase)
    }

    @Test
    fun `a second route or a busy engine is refused`() {
        begin()
        assertEquals(ProgramEngine.RESULT_BUSY, engine.begin("route:other", "Інший", climb))
    }

    @Test
    fun `the route engine and its port have no path to speed or stop`() {
        val src = File("src/main/kotlin/io/github/lakie/treadmill/console/route").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertTrue(src.isNotEmpty())
        val code = src.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n") { it.substringBefore("//") }
        for (bad in listOf(Regex("""\bstop\s*\("""), Regex("""\bsetSpeed\s*\("""), Regex("""\bstart\s*\("""))) {
            assertFalse(bad.containsMatchIn(code), "у маршруті знайдено ${bad.pattern}")
        }
        val port = RouteInclinePort::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(setOf("setIncline", "release"), port)
    }

    @Test
    fun `random frames and taps never produce a speed command, a stop, or an incline above the limit`() {
        val r = kotlin.random.Random(3)
        repeat(30) { seed ->
            val p = Port()
            var lim = ProfileLimits(null, r.nextInt(0, 16))
            val e = RouteEngine(p, { lim }, { now })
            var s = 0
            var inc = r.nextInt(0, 16)
            repeat(400) {
                now += r.nextLong(100, 2_500)
                val belt = listOf(Belt.MOVING, Belt.MOVING, Belt.MOVING, Belt.IDLE, Belt.COUNTDOWN, Belt.BRAKING).random(r)
                s += r.nextInt(0, 8)
                val t = Telemetry(listOf(LinkStatus.CONNECTED, LinkStatus.CONNECTED, LinkStatus.STALE).random(r), belt, speedTenthsKmh = r.nextInt(0, 200), inclinePercent = inc, automaticSource = listOf(null, "program", "program", "x").random(r), automaticPaused = r.nextInt(10) == 0)
                val n0 = p.inclines().size
                val limNow = lim.maxInclinePercent ?: 15
                e.onTelemetry(t, s)
                when (r.nextInt(40)) {
                    0 -> e.begin("r$seed", "r", climb, startAtMeters = r.nextDouble(0.0, 3_000.0))
                    1 -> e.resume()
                    2 -> e.cooldown()
                    3 -> e.cancel()
                    4 -> e.onServiceLost()
                    5 -> lim = ProfileLimits(null, r.nextInt(0, 16))
                }
                for (c in p.inclines().drop(n0)) {
                    // Угору — не вище ліміту; униз з-над ліміту — можна (правило лінку: лише вниз).
                    if (c > inc) assertTrue(c <= limNow, "підвищення до $c при ліміті $limNow")
                    inc = c
                }
            }
            assertTrue(p.calls.all { it.startsWith("incline:") || it == "release" })
            assertTrue(p.inclines().all { it in 0..15 })
        }
    }

    private fun abs(x: Int) = kotlin.math.abs(x)

    @Test
    fun `a speed change holds the next incline step for 3 s (second guard to the link carrying our speed target)`() {
        speed = 120
        begin(at = 250.0) // на підйомі 8 %: крок 1 % раз на 2 с
        run(4)
        val before = port.inclines().size
        assertTrue(before > 0, "маршрут крокує вгору")
        // Людина знижує 12→6 кнопками: проміжні кадри 10, 8, 6 — кожен тримає крок 3 с.
        listOf(100, 80, 60).forEach { s ->
            speed = s
            run(1)
        }
        run(2)
        assertEquals(before, port.inclines().size, "3 с після останньої зміни швидкості — без кроку нахилу")
        run(2)
        assertTrue(port.inclines().size > before, "далі маршрут крокує як звичайно")
    }
}
