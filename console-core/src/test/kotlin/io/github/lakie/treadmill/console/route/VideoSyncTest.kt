package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.route.RouteFixtures.profile
import io.github.lakie.treadmill.console.route.RouteFixtures.track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoSyncTest {
    // ------------------------------------------------------------ Дистанція ↔ час відео

    @Test
    fun `video position follows distance, with the sidecar offset`() {
        val p = profile(track(2_000.0, speedMps = 2.5))
        val tl = RouteTimeline(p, videoOffsetMs = 12_500, videoDurationMs = 900_000)
        assertEquals(12_500, tl.videoMsAt(0.0))
        near(12_500 + 400_000L, tl.videoMsAt(1_000.0), 500)
        assertEquals(tl.videoMsAt(2_000.0), tl.videoMsAt(5_000.0), "за кінцем маршруту — кінець треку")
        // Від'ємний зсув: відео ввімкнули пізніше за трек — початок треку до початку відео.
        val late = RouteTimeline(p, videoOffsetMs = -30_000, videoDurationMs = 900_000)
        assertEquals(0, late.videoMsAt(0.0))
        near(370_000L, late.videoMsAt(1_000.0), 500)
        // Позиція не виходить за тривалість відео.
        assertEquals(900_000, RouteTimeline(p, videoOffsetMs = 200_000, videoDurationMs = 900_000).videoMsAt(2_000.0))
    }

    @Test
    fun `track without time maps distance linearly onto the video duration`() {
        val p = profile(track(2_000.0, speedMps = null))
        assertFalse(RouteTimeline(p).canSync)
        assertNull(RouteTimeline(p).videoMsAt(100.0))
        val tl = RouteTimeline(p, videoDurationMs = 1_000_000)
        assertTrue(tl.canSync)
        near(500_000L, tl.videoMsAt(1_000.0), 300)
        assertEquals(2.0, tl.recordedSpeedAt(1_000.0)!!, 0.01)
    }

    @Test
    fun `base rate is belt speed over recording speed`() {
        val tl = RouteTimeline(profile(track(2_000.0, speedMps = 5 / 3.6)))
        assertEquals(1.0, tl.baseRate(1_000.0, 50), 0.02)
        assertEquals(2.0, tl.baseRate(1_000.0, 100), 0.04)
        assertEquals(0.6, tl.baseRate(1_000.0, 30), 0.02)
    }

    // ------------------------------------------------------------ Rate

    @Test
    fun `rate is clamped to the configured range`() {
        val s = VideoSync(VideoSyncConfig(minRate = 0.5, maxRate = 2.0))
        assertEquals(2.0, s.update(0, 10_000, 3.0, true, 10_000).rate)
        val t = VideoSync(VideoSyncConfig(minRate = 0.5, maxRate = 2.0))
        assertEquals(0.5, t.update(0, 10_000, 0.2, true, 10_000).rate)
        val u = VideoSync(VideoSyncConfig(minRate = 0.75, maxRate = 1.5))
        assertEquals(1.5, u.update(0, 10_000, 3.0, true, 10_000).rate)
    }

    @Test
    fun `rate changes are smoothed and monotonic, tiny changes are not sent`() {
        val s = VideoSync()
        assertEquals(1.0, s.update(0, 0, 1.0, true, 0).rate)
        val rates = ArrayList<Double>()
        var now = 0L
        for (i in 1..80) {
            now += 250
            s.update(now, now * 3 / 2, 1.5, true, now * 3 / 2).rate?.let { rates += it }
        }
        assertTrue(rates.first() < 1.2, "не стрибок, а плавно: ${rates.first()}")
        assertEquals(1.5, s.currentRate, 0.025)
        assertEquals(rates.sorted(), rates, "монотонно до цілі")
        assertTrue(rates.zipWithNext().all { (a, b) -> b - a >= 0.019 }, "кроки не дрібніші за 0,02: $rates")
        val before = rates.size
        val near = s.currentRate + 0.005
        repeat(10) {
            now += 250
            s.update(now, now * 3 / 2, near, true, now * 3 / 2).rate?.let { rates += it }
        }
        assertEquals(before, rates.size, "зміна на 0,005 — без нового rate")
    }

    @Test
    fun `drift is corrected softly by rate, a big drift by one seek`() {
        val behind = VideoSync()
        val r1 = behind.update(0, 13_000, 1.0, true, 10_000).rate!!
        assertEquals(1.3, r1, 0.001, "відстає на 3 с — +30 % (межа поправки)")
        val ahead = VideoSync()
        val r2 = ahead.update(0, 10_000, 1.0, true, 11_000).rate!!
        assertEquals(0.9, r2, 0.001, "попереду на 1 с — -10 %")

        val far = VideoSync()
        val c = far.update(0, 60_000, 1.0, true, 10_000)
        assertEquals(60_000, c.seekToMs)
        assertTrue(c.play)
        // Плеєр ще показує стару позицію — повторного seek немає, доки не вляжеться.
        assertNull(far.update(500, 60_500, 1.0, true, 10_000).seekToMs)
        assertNull(far.update(2_000, 62_000, 1.0, true, 10_500).seekToMs)
        assertNotNull(far.update(3_000, 63_000, 1.0, true, 10_500).seekToMs, "після вляжки — знову seek")
    }

    @Test
    fun `belt stopped - video paused, and resumes straight at the right rate`() {
        val s = VideoSync()
        s.update(0, 0, 1.0, true, 0)
        val stop = s.update(500, 500, 1.0, false, 500)
        assertFalse(stop.play)
        assertNull(stop.seekToMs)
        assertFalse(s.update(1_000, 500, 0.0, true, 500).play, "швидкість 0 — теж пауза")
        val go = s.update(5_000, 500, 1.8, true, 500)
        assertTrue(go.play)
        assertEquals(1.8, go.rate!!, 0.001, "після паузи без розгону з минулого rate")
    }

    @Test
    fun `without rate support - pause while ahead, seek when far behind`() {
        val s = VideoSync()
        val first = s.update(0, 10_000, 0.6, true, 10_000, RateMode.DISCRETE)
        assertTrue(first.play)
        assertEquals(1.0, first.rate, "без rate — завжди 1×")
        assertTrue(s.update(1_000, 10_000, 0.6, true, 11_000, RateMode.DISCRETE).play, "попереду на 1 с — ще граємо")
        assertFalse(s.update(2_000, 10_500, 0.6, true, 12_100, RateMode.DISCRETE).play, "попереду на 1,6 с — пауза")
        assertFalse(s.update(3_000, 11_500, 0.6, true, 12_100, RateMode.DISCRETE).play, "наздоганяє")
        assertTrue(s.update(4_000, 12_200, 0.6, true, 12_100, RateMode.DISCRETE).play, "наздогнав — грає")
        val far = s.update(5_000, 20_000, 2.0, true, 13_000, RateMode.DISCRETE)
        assertEquals(20_000, far.seekToMs)
        assertNull(far.rate)
    }

    // ------------------------------------------------------------ YouTube за швидкістю автора

    @Test
    fun `pace sync - belt over author speed, quantized to player rates with hysteresis`() {
        val s = PaceSync(PaceSync.WALK_KMH, allowed = PaceSync.YOUTUBE_RATES)
        assertEquals(2.0, s.update(0, 100, true).rate)
        val t = PaceSync(PaceSync.RUN_KMH, allowed = PaceSync.YOUTUBE_RATES)
        assertEquals(1.0, t.update(0, 100, true).rate)
        var now = 0L
        // 11,3 км/год / 10 = 1,13 — ближче до 1,25, але в межах гістерезису від 1,0.
        repeat(40) { now += 250; t.update(now, 113, true) }
        assertEquals(1.0, t.currentRate)
        repeat(40) { now += 250; t.update(now, 122, true) }
        assertEquals(1.25, t.currentRate)
        assertFalse(t.update(now + 250, 0, true).play)
        assertFalse(t.update(now + 500, 100, false).play)
    }

    @Test
    fun `pace sync without a rate list is continuous and clamped`() {
        val s = PaceSync(5.0)
        assertEquals(0.5, s.update(0, 15, true).rate)
        val t = PaceSync(5.0, VideoSyncConfig(maxRate = 1.5))
        assertEquals(1.5, t.update(0, 120, true).rate)
        val u = PaceSync(4.0)
        assertEquals(1.38, u.update(0, 55, true).rate)
    }

    // ------------------------------------------------------------ Чи плеєр приймає rate

    @Test
    fun `rate probe - detects a decoder that ignores the rate and one that obeys`() {
        val ignoring = RateProbe()
        var now = 0L
        var pos = 0L
        repeat(20) {
            ignoring.onProgress(now, pos, 1.5, playing = true, seeked = false)
            now += 500
            pos += 500
        }
        assertEquals(false, ignoring.supported)

        val obeying = RateProbe()
        now = 0
        pos = 0
        repeat(20) {
            obeying.onProgress(now, pos, 1.5, playing = true, seeked = false)
            now += 500
            pos += 750
        }
        assertEquals(true, obeying.supported)

        val unsure = RateProbe()
        now = 0
        pos = 0
        repeat(20) {
            unsure.onProgress(now, pos, 1.05, playing = true, seeked = false)
            now += 500
            pos += 500
        }
        assertNull(unsure.supported, "rate близький до 1 — судити не можна")

        val seeks = RateProbe()
        now = 0
        pos = 0
        repeat(40) { i ->
            seeks.onProgress(now, pos, 1.5, playing = true, seeked = i % 5 == 0)
            now += 500
            pos += 500
        }
        assertNull(seeks.supported, "seek кожні 2,5 с перериває вікно")
    }

    /** Плеєр-модель: позиція йде з rate (або з 1×, якщо [honorsRate] = false). */
    private class FakePlayer(val honorsRate: Boolean) {
        var pos = 0L
        var playing = false
        var rate = 1.0
        var seeks = 0
        fun apply(c: VideoCommand?) {
            if (c == null) return
            c.seekToMs?.let { pos = it; seeks++ }
            c.rate?.let { rate = it }
            playing = c.play
        }
        fun advance(ms: Long) {
            if (playing) pos += (ms * (if (honorsRate) rate else 1.0)).toLong()
        }
        fun view() = VideoPlayerView(true, playing, pos)
    }

    private fun driveRoute(honorsRate: Boolean, beltTenths: Int = 108, seconds: Int = 600): Triple<RouteVideoDriver, FakePlayer, List<Long>> {
        val p = profile(track(3_000.0, speedMps = 2.5)) // запис 9 км/год
        val tl = RouteTimeline(p, 0, 1_300_000)
        val d = RouteVideoDriver(tl)
        val pl = FakePlayer(honorsRate)
        var meters = 0.0
        val errors = ArrayList<Long>()
        var now = 0L
        repeat(seconds * 4) {
            now += 250
            meters += beltTenths / 36.0 * 0.25
            pl.advance(250)
            val st = RouteStatus.NONE.copy(phase = RoutePhase.RUNNING, distanceMeters = meters, totalMeters = p.totalMeters)
            pl.apply(d.tick(now, st, beltTenths, true, pl.view()))
            errors += tl.videoMsAt(meters)!! - pl.pos
        }
        return Triple(d, pl, errors)
    }

    @Test
    fun `driver - continuous rate keeps the video on the runner without seeks`() {
        val (d, pl, err) = driveRoute(honorsRate = true)
        assertEquals(RateMode.CONTINUOUS, d.mode)
        assertEquals(1.2, d.rate, 0.03)
        assertEquals(0, pl.seeks)
        assertTrue(err.drop(200).all { kotlin.math.abs(it) < 1_500 }, "розходження ${err.drop(200).maxOf { kotlin.math.abs(it) }}")
    }

    @Test
    fun `driver - a decoder that ignores the rate falls back to discrete pause and seek`() {
        val (d, pl, err) = driveRoute(honorsRate = false)
        assertEquals(RateMode.DISCRETE, d.mode)
        assertEquals(1.0, pl.rate, "після відмови — 1×")
        assertTrue(pl.seeks in 1..80, "seek-ів ${pl.seeks}")
        assertTrue(err.drop(200).all { it in -2_000..6_000 }, "розходження ${err.drop(200).minOrNull()}..${err.drop(200).maxOrNull()}")
        // Повільніше за запис — відео час від часу чекає на паузі, без seek-ів.
        val (_, slow, slowErr) = driveRoute(honorsRate = false, beltTenths = 60)
        assertEquals(0, slow.seeks)
        assertTrue(slowErr.drop(200).all { it in -2_000..500 })
    }

    @Test
    fun `driver - belt stopped or route over means paused video, not ready means nothing`() {
        val p = profile(track(1_000.0))
        val d = RouteVideoDriver(RouteTimeline(p))
        val st = RouteStatus.NONE.copy(phase = RoutePhase.RUNNING, distanceMeters = 100.0, totalMeters = p.totalMeters)
        assertNull(d.tick(0, st, 100, true, VideoPlayerView(false, false, 0)))
        assertFalse(d.tick(250, st, 0, false, VideoPlayerView(true, true, 0))!!.play)
        assertFalse(d.tick(500, st.copy(phase = RoutePhase.FINISHED), 100, true, VideoPlayerView(true, true, 0))!!.play)
        assertTrue(d.tick(750, st.copy(phase = RoutePhase.PAUSED), 100, true, VideoPlayerView(true, false, 0))!!.play, "пауза нахилу — відео йде")
        d.rateRefused()
        assertEquals(1.0, d.tick(1_000, st, 100, true, VideoPlayerView(true, true, 40_000))!!.rate)
        assertEquals(1.0, d.rate)
    }

    private fun near(expected: Long, actual: Long?, tolerance: Long) {
        assertNotNull(actual)
        assertTrue(kotlin.math.abs(expected - actual) <= tolerance, "очікували $expected ± $tolerance, маємо $actual")
    }
}
