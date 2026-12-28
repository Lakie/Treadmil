package io.github.lakie.treadmill.console.route

import kotlin.test.assertIs

/** Синтетичні треки: на північ від 50° пн. ш., крок [stepM], висота й час — функції дистанції. */
internal object RouteFixtures {
    const val M_PER_DEG_LAT = Math.PI / 180 * 6_371_008.8
    const val T0 = 1_714_547_553_000L

    fun track(
        lengthM: Double,
        stepM: Double = 5.0,
        speedMps: Double? = 2.5,
        elevation: ((Double) -> Double)? = { 100.0 },
    ): RawTrack {
        val n = (lengthM / stepM).toInt() + 1
        val pts = List(n) { i ->
            val d = i * stepM
            TrackPoint(50.0 + d / M_PER_DEG_LAT, 30.0, elevation?.invoke(d), speedMps?.let { T0 + (d / it * 1000).toLong() })
        }
        return RawTrack(TrackFormat.GPX, pts, "тест", truncated = false, rejected = 0)
    }

    fun profile(track: RawTrack, p: RouteProcessing = RouteProcessing()): RouteProfile = assertIs<RouteBuild.Ok>(RouteProfile.build(track, p)).profile

    /** Пагорб: рівно 200 м, підйом [upPct] % на [upM] м, рівно 100 м, спуск тим самим нахилом, рівно до кінця. */
    fun hill(upPct: Double, upM: Double = 400.0, total: Double = 2_000.0): (Double) -> Double = { d ->
        val top = upM * upPct / 100
        when {
            d < 200 -> 100.0
            d < 200 + upM -> 100.0 + (d - 200) * upPct / 100
            d < 300 + upM -> 100.0 + top
            d < 300 + 2 * upM -> 100.0 + top - (d - 300 - upM) * upPct / 100
            else -> 100.0
        }.also { require(total > 300 + 2 * upM) }
    }
}
