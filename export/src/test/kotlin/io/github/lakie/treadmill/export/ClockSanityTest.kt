package io.github.lakie.treadmill.export

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClockSanityTest {
    private val r804Boot = 1_293_890_400_000L // 2011-01-01 14:00 UTC: R804 без батарейки RTC
    private val dec2026 = 1_798_000_000_000L

    @Test
    fun `R804 boot time and anything before 2026 is invalid`() {
        assertFalse(ClockSanity.isValid(r804Boot))
        assertFalse(ClockSanity.isValid(0))
        assertFalse(ClockSanity.isValid(-1))
        assertFalse(ClockSanity.isValid(ClockSanity.MIN_VALID_MILLIS - 1))
        assertTrue(ClockSanity.isValid(ClockSanity.MIN_VALID_MILLIS))
        assertTrue(ClockSanity.isValid(dec2026))
    }

    @Test
    fun `not before build time and not absurdly far in the future`() {
        assertFalse(ClockSanity.isValid(dec2026, notBefore = dec2026 + 1))
        assertTrue(ClockSanity.isValid(dec2026, notBefore = dec2026))
        assertFalse(ClockSanity.isValid(ClockSanity.MAX_VALID_MILLIS))
        assertFalse(ClockSanity.isValid(Long.MAX_VALUE))
    }

    @Test
    fun `monotonic marks become wall time after a forward jump into range`() {
        var wall = r804Boot
        var mono = 10_000L
        val c = WallClock({ wall }, { mono })
        val start = c.monoNow()
        mono += 600_000
        wall += 600_000
        assertFalse(c.isValid)
        assertNull(c.wallAt(start))
        // Android узяв час з мережі: стрибок уперед на 16 років.
        wall = dec2026
        assertTrue(c.isValid)
        assertEquals(dec2026 - 600_000, c.wallAt(start))
        assertNull(c.wallAt(mono + 1), "мітка з майбутнього — іншого завантаження")
        // Відкат назад (збій) — знову невалідний.
        wall = r804Boot
        assertNull(c.wallAt(start))
    }
}
