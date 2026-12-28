package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.ProfileLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HomeTilesTest {
    private val noLimits = ProfileLimits(null, null)
    private val walking = PersonalSpeeds(mapOf(SpeedRef.E to 30, SpeedRef.W to 45))

    private fun tile(title: String) = HomeTiles.DEFAULTS.single { it.title == title }

    @Test
    fun `tiles are short non-intense library workouts`() {
        assertEquals(listOf("Ходьба", "Підйом", "Біг"), HomeTiles.DEFAULTS.map { it.title })
        for (t in HomeTiles.DEFAULTS) {
            val w = t.workout
            assertTrue(Recommender.autoAllowed(w), w.id)
            assertTrue(w.totalSeconds <= 30 * 60, w.id)
            assertTrue(w.speedRefs.all { it == SpeedRef.E || it == SpeedRef.W || it == SpeedRef.J }, w.id)
        }
        assertEquals(setOf(SpeedRef.E, SpeedRef.W), tile("Ходьба").workout.speedRefs.toSet())
        assertTrue(tile("Підйом").workout.maxInclinePct > 0)
        assertTrue(SpeedRef.J in tile("Біг").workout.speedRefs)
    }

    @Test
    fun `summary uses personal speeds and profile limits`() {
        val s = HomeTiles.summary(tile("Ходьба"), walking, noLimits)
        assertEquals(30..45, s.speedRange)
        assertEquals("30 хв · 3,0–4,5 км/год · 0 %", s.line)

        val hills = HomeTiles.summary(tile("Підйом"), walking, ProfileLimits(40, 2))
        assertEquals(30..40, hills.speedRange)
        assertEquals(2, hills.maxIncline)
        assertEquals("30 хв · 3,0–4,0 км/год · до 2 %", hills.line)
    }

    @Test
    fun `missing speeds are named on the tile instead of a guess`() {
        val run = HomeTiles.summary(tile("Біг"), walking, noLimits)
        assertEquals(listOf(SpeedRef.J), run.missing)
        assertEquals(null, run.speedRange)
        assertEquals("30 хв · 0 % · задайте швидкість J", run.line)
        val empty = HomeTiles.summary(tile("Ходьба"), PersonalSpeeds(), noLimits)
        assertEquals("30 хв · 0 % · задайте швидкість E, W", empty.line)
    }
}
