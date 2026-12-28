package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.route.RouteFixtures.M_PER_DEG_LAT
import io.github.lakie.treadmill.console.route.RouteFixtures.T0
import io.github.lakie.treadmill.console.route.RouteFixtures.hill
import io.github.lakie.treadmill.console.route.RouteFixtures.profile
import io.github.lakie.treadmill.console.route.RouteFixtures.track
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteProfileTest {
    @Test
    fun `haversine - a degree of latitude and a known city distance`() {
        assertEquals(M_PER_DEG_LAT, RouteProfile.haversineMeters(50.0, 30.0, 51.0, 30.0), 0.01)
        // Київ (Майдан) — Львів (Ринок) ≈ 467,6 км по дузі великого кола.
        assertEquals(467_600.0, RouteProfile.haversineMeters(50.4501, 30.5234, 49.8419, 24.0316), 1_500.0)
        assertEquals(0.0, RouteProfile.haversineMeters(10.0, 10.0, 10.0, 10.0))
    }

    @Test
    fun `distance, duration and recording speed from the points`() {
        val p = profile(track(2_000.0, speedMps = 2.5))
        assertEquals(2_000.0, p.totalMeters, 1.0)
        assertEquals(800.0, p.durationSeconds!!, 1.0)
        assertEquals(2.5, p.recordedSpeedAt(1_000.0)!!, 0.05)
        assertEquals(400.0, p.timeAt(1_000.0)!!, 1.0)
        assertTrue(p.hasTime && p.hasElevation)
    }

    @Test
    fun `constant slope gives that incline, steeper than 15 is 15, descents are 0, the limit cuts`() {
        val five = profile(track(1_500.0, elevation = { 100 + it * 0.05 }))
        assertEquals(5.0, five.gradeAt(700.0), 0.05)
        assertEquals(5, five.inclineFor(700.0, null))
        assertEquals(3, five.inclineFor(700.0, 3))
        assertEquals(1.0, five.clippedShare(3), 0.001)
        assertEquals(0.0, five.clippedShare(5))
        assertEquals(75.0, five.ascentMeters, 1.0)

        val steep = profile(track(1_000.0, elevation = { 100 + it * 0.25 }))
        assertEquals(15, steep.inclineFor(500.0, null))
        assertEquals(15, steep.maxIncline(null))
        assertEquals(8, steep.maxIncline(8))

        val down = profile(track(1_000.0, elevation = { 300 - it * 0.08 }))
        assertEquals(-8.0, down.gradeAt(500.0), 0.1)
        assertEquals(0, down.inclineFor(500.0, null))
        assertEquals(0.0, down.ascentMeters, 0.5)
        assertEquals(80.0, down.descentMeters, 1.0)
    }

    @Test
    fun `GPS elevation noise is smoothed out over the window`() {
        val r = Random(42)
        val noisy = profile(track(3_000.0, stepM = 3.0, elevation = { 200 + (r.nextDouble() - 0.5) * 3.0 }))
        for (d in 100..2_900 step 50) {
            assertTrue(abs(noisy.gradeAt(d.toDouble())) < 1.5, "нахил ${noisy.gradeAt(d.toDouble())} на $d м")
            assertTrue(noisy.inclineFor(d.toDouble(), null) <= 1, "доріжка лишається майже рівною")
        }
        assertTrue(noisy.ascentMeters < 15, "набір висоти з шуму: ${noisy.ascentMeters}")
    }

    @Test
    fun `wider window - smoother grade at the foot of a hill`() {
        val t = track(2_000.0, elevation = hill(10.0))
        val narrow = profile(t, RouteProcessing(gradeWindowMeters = 40.0))
        val wide = profile(t, RouteProcessing(gradeWindowMeters = 120.0))
        // Біля підніжжя (200 м) вузьке вікно різкіше.
        assertTrue(narrow.gradeAt(215.0) > wide.gradeAt(215.0))
        assertEquals(10.0, narrow.gradeAt(400.0), 0.3)
        assertEquals(10.0, wide.gradeAt(400.0), 0.5)
    }

    @Test
    fun `an elevation spike is filtered, the grade does not jump`() {
        val base = track(1_000.0, elevation = { 100.0 })
        val pts = base.points.toMutableList()
        pts[100] = pts[100].copy(elevationMeters = 180.0)
        pts[101] = pts[101].copy(elevationMeters = 20.0)
        val p = profile(base.copy(points = pts))
        for (d in 0..1_000 step 10) assertEquals(0, p.inclineFor(d.toDouble(), null), "на $d м")
        assertTrue(p.fixedPoints >= 2)
        assertEquals(0.0, p.ascentMeters, 0.5)
    }

    @Test
    fun `a GPS jump far away is dropped and does not add distance`() {
        val base = track(1_000.0, speedMps = 2.5)
        val pts = base.points.toMutableList()
        pts[50] = pts[50].copy(lat = pts[50].lat!! + 0.02) // ~2,2 км убік за 2 с
        val p = profile(base.copy(points = pts))
        assertEquals(1_000.0, p.totalMeters, 2.0)
        assertTrue(p.fixedPoints >= 1)
    }

    @Test
    fun `author standing still - time jumps over the stop, distance does not grow`() {
        val pts = ArrayList<TrackPoint>()
        var t = T0
        for (i in 0..100) {
            pts += TrackPoint(50.0 + i * 5 / M_PER_DEG_LAT, 30.0, 100.0, t)
            t += 2_000
            if (i == 50) repeat(30) { // світлофор: 60 с на місці
                pts += TrackPoint(50.0 + i * 5 / M_PER_DEG_LAT, 30.0, 100.0, t)
                t += 2_000
            }
        }
        val p = profile(RawTrack(TrackFormat.GPX, pts, null, false, 0))
        assertEquals(500.0, p.totalMeters, 1.0)
        val before = p.timeAt(245.0)!!
        val after = p.timeAt(255.0)!!
        assertTrue(after - before > 60, "стоянку перескочено: $before → $after")
        assertTrue(p.recordedSpeedAt(250.0)!! < 1.0, "на стоянці швидкість запису мала")
        for (d in 5..500 step 5) assertTrue(p.timeAt(d.toDouble())!! >= p.timeAt(d - 5.0)!!)
    }

    @Test
    fun `non-monotonic or missing times are repaired, a track without time has no timeline`() {
        val base = track(1_000.0, speedMps = 2.0)
        val pts = base.points.toMutableList()
        pts[30] = pts[30].copy(timeMillis = T0 - 10_000_000) // назад у часі
        pts[60] = pts[60].copy(timeMillis = null)
        val p = profile(base.copy(points = pts))
        assertEquals(500.0, p.durationSeconds!!, 2.0)
        assertEquals(150.0, p.timeAt(300.0)!!, 1.0)

        val untimed = profile(track(1_000.0, speedMps = null))
        assertFalse(untimed.hasTime)
        assertNull(untimed.timeAt(100.0))
        assertNull(untimed.recordedSpeedAt(100.0))
    }

    @Test
    fun `a track without elevation is flat, incline control impossible`() {
        val p = profile(track(1_000.0, elevation = null))
        assertFalse(p.hasElevation)
        assertEquals(0, p.inclineFor(500.0, null))
        assertEquals(0.0, p.ascentMeters)
        assertNull(p.elevationAt(10.0))
    }

    @Test
    fun `a sparse track with some elevations missing is interpolated`() {
        val base = track(2_000.0, stepM = 100.0, elevation = { 100 + it * 0.04 })
        val pts = base.points.mapIndexed { i, pt -> if (i % 3 == 1) pt.copy(elevationMeters = null) else pt }
        val p = profile(base.copy(points = pts))
        assertEquals(4.0, p.gradeAt(1_000.0), 0.2)
    }

    @Test
    fun `too short or degenerate tracks fail`() {
        assertIs<RouteBuild.Failed>(RouteProfile.build(track(30.0)))
        val same = RawTrack(TrackFormat.GPX, List(10) { TrackPoint(50.0, 30.0, 100.0, T0 + it * 1000L) }, null, false, 0)
        assertIs<RouteBuild.Failed>(RouteProfile.build(same))
    }

    @Test
    fun `climb ahead - distance and peak, nothing when already climbing or flat`() {
        val p = profile(track(2_000.0, elevation = hill(6.0)))
        val c = assertNotNull(p.climbAhead(0.0))
        assertTrue(c.inMeters in 150.0..200.0, "до підйому ${c.inMeters}")
        assertEquals(6, c.peakIncline)
        assertNull(p.climbAhead(400.0), "уже на підйомі")
        assertNull(p.climbAhead(1_300.0), "попереду рівно")
        assertNull(profile(track(2_000.0)).climbAhead(0.0))
    }

    @Test
    fun `ascent between two points of the route`() {
        val p = profile(track(2_000.0, elevation = hill(5.0)))
        assertEquals(20.0, p.ascentMeters, 1.5)
        assertEquals(10.0, p.ascentBetween(0.0, 400.0), 1.5)
        assertEquals(0.0, p.ascentBetween(800.0, 2_000.0), 0.5)
        assertEquals(0.0, p.ascentBetween(500.0, 400.0))
    }

    @Test
    fun `elevation series for the chart`() {
        val p = profile(track(1_000.0, elevation = { 100 + it * 0.02 }))
        val s = p.elevationSeries(11)
        assertEquals(11, s.size)
        assertEquals(0.0, s.first().first)
        assertEquals(p.totalMeters, s.last().first, 0.01)
        assertTrue(s.last().second > s.first().second)
    }

    @Test
    fun `parse and build a real-looking GPX end to end`() {
        val gpx = buildString {
            append("""<gpx><trk><trkseg>""")
            for (i in 0..400) {
                val d = i * 5.0
                append("""<trkpt lat="${50.0 + d / M_PER_DEG_LAT}" lon="30.0"><ele>${100 + hill(8.0)(d) - 100}</ele><time>""")
                append(isoAt(T0 + i * 2_000L)).append("</time></trkpt>")
            }
            append("</trkseg></trk></gpx>")
        }
        val raw = assertIs<TrackParseResult.Ok>(TrackParser.parse(gpx, TrackFormat.GPX)).track
        val p = profile(raw)
        assertEquals(2_000.0, p.totalMeters, 2.0)
        assertEquals(8, p.maxIncline(null))
        assertEquals(800.0, p.durationSeconds!!, 0.5)
    }

    private fun isoAt(ms: Long): String {
        val s = ms / 1000
        val days = s / 86_400
        val sod = s % 86_400
        // Лише травень 2024 (тести): день від 2024-05-01.
        val day = 1 + (days - 19_844)
        return "2024-05-%02dT%02d:%02d:%02dZ".format(day, sod / 3600, sod % 3600 / 60, sod % 60)
    }
}
