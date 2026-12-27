package io.github.lakie.treadmill.export

import java.util.Locale
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExportTextTest {
    @Test
    fun isoUtcKnownMoments() {
        assertEquals("1970-01-01T00:00:00Z", ExportText.isoUtc(0))
        assertEquals("2026-12-27T07:30:05Z", ExportText.isoUtc(1_798_356_605_000))
        assertEquals("2026-12-27T07:30:05Z", ExportText.isoUtc(1_798_356_605_999)) // мілісекунди відкидаються
        assertEquals("2024-02-29T23:59:59Z", ExportText.isoUtc(1_709_251_199_000))
        assertEquals("2000-03-01T00:00:00Z", ExportText.isoUtc(951_868_800_000))
        assertEquals("2100-12-31T12:00:00Z", ExportText.isoUtc(4_133_937_600_000))
    }

    @Test
    fun isoUtcMatchesJavaTimeForManyMoments() {
        var t = 0L
        while (t < 4_200_000_000_000L) {
            assertEquals(java.time.Instant.ofEpochSecond(t / 1000).toString(), ExportText.isoUtc(t))
            t += 7_777_777_777L
        }
    }

    @Test
    fun localStampAppliesOffsetAcrossMidnight() {
        // 2024-02-29 23:59:59 UTC у Києві (UTC+2) — уже 1 березня.
        assertEquals("2024-03-01_0159", ExportText.localStamp(1_709_251_199_000, 2 * 3_600_000))
        assertEquals("2024-02-29_2359", ExportText.localStamp(1_709_251_199_000, 0))
        // Від'ємний зсув (UTC−5).
        assertEquals("2024-02-29_1859", ExportText.localStamp(1_709_251_199_000, -5 * 3_600_000))
        // Літній час: TimeZone дає зсув на конкретний момент (Київ, липень — UTC+3).
        val kyiv = TimeZone.getTimeZone("Europe/Kyiv")
        val july = 1_783_000_000_000L
        assertEquals(3 * 3_600_000, kyiv.getOffset(july))
    }

    @Test
    fun fixedIsLocaleIndependent() {
        val saved = Locale.getDefault()
        try {
            for (l in listOf(Locale.forLanguageTag("uk-UA"), Locale.GERMANY, Locale.forLanguageTag("ar-EG"), Locale.forLanguageTag("hi-IN-u-nu-deva"))) {
                Locale.setDefault(l)
                assertEquals("5.0", ExportText.fixed(5.0, 1))
                assertEquals("1234567.125", ExportText.fixed(1_234_567.125, 3))
                assertEquals("2026-12-27T07:30:05Z", ExportText.isoUtc(1_798_356_605_000))
            }
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun fixedRounding() {
        assertEquals("1.389", ExportText.fixed(50 / 36.0, 3))
        assertEquals("0.0", ExportText.fixed(-0.04, 1))
        assertEquals("-0.1", ExportText.fixed(-0.06, 1))
        assertEquals("3", ExportText.fixed(2.5, 0))
        assertEquals("0.05", ExportText.fixed(0.05, 2))
        assertFailsWith<IllegalArgumentException> { ExportText.fixed(Double.NaN, 1) }
        assertFailsWith<IllegalArgumentException> { ExportText.fixed(1.0, 7) }
        assertFailsWith<IllegalArgumentException> { ExportText.isoUtc(-1) }
    }
}
