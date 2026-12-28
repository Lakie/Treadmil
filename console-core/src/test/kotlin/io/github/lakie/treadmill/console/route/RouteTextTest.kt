package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.route.RouteFixtures.hill
import io.github.lakie.treadmill.console.route.RouteFixtures.profile
import io.github.lakie.treadmill.console.route.RouteFixtures.track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteTextTest {
    @Test
    fun `summary and duration`() {
        val p = profile(track(2_000.0, elevation = hill(5.0)))
        assertEquals("2,0 км · ↑ 20 м · 13 хв", RouteText.summary(p))
        assertEquals("1 год 05 хв", RouteText.duration(3_900.0))
        assertEquals("0 хв", RouteText.duration(-5.0))
        assertEquals("1,0 км", RouteText.summary(profile(track(1_000.0, speedMps = null, elevation = null))))
    }

    @Test
    fun `incline note tells when the profile limit clips the route`() {
        val p = profile(track(2_000.0, elevation = hill(8.0)))
        assertEquals("Найбільший нахил 8 %", RouteText.inclineNote(p, null))
        assertEquals("Найбільший нахил 8 %", RouteText.inclineNote(p, 10))
        assertTrue(RouteText.inclineNote(p, 5).startsWith("Найбільший нахил 5 % — нахил обрізано лімітом профілю на "), RouteText.inclineNote(p, 5))
        assertTrue(RouteText.inclineNote(profile(track(2_000.0, elevation = hill(25.0, upM = 200.0))), null).endsWith("крутіше доріжка не вміє"))
        assertEquals("Маршрут рівний: нахил 0 %", RouteText.inclineNote(profile(track(1_000.0)), null))
        assertTrue(RouteText.inclineNote(profile(track(1_000.0, elevation = null)), null).startsWith("У треку немає висот"))
    }

    @Test
    fun `climb ahead, progress and rate texts`() {
        assertEquals("Попереду підйом 5 % через 200 м", RouteText.climbAhead(ClimbAhead(212.0, 5, 100.0), null))
        assertEquals("Попереду підйом 3 % через 50 м (обрізано лімітом)", RouteText.climbAhead(ClimbAhead(10.0, 7, 100.0), 3))
        assertNull(RouteText.climbAhead(null, 3))
        val s = RouteStatus.NONE.copy(phase = RoutePhase.RUNNING, distanceMeters = 2_340.0, totalMeters = 7_450.0)
        assertEquals("Пройдено 2,3 км · залишилось 5,1 км", RouteText.progress(s))
        assertEquals("Відео ×1,25", RouteText.rate(1.25, RateMode.CONTINUOUS))
        assertEquals("Відео ×0,8", RouteText.rate(0.8, RateMode.CONTINUOUS))
        assertEquals("Відео ×2", RouteText.rate(2.0, RateMode.CONTINUOUS))
        assertEquals("Відео ×1,07", RouteText.rate(1.07, RateMode.CONTINUOUS))
        assertEquals("Відео ×1 (пауза й перемотування)", RouteText.rate(1.4, RateMode.DISCRETE))
    }
}
