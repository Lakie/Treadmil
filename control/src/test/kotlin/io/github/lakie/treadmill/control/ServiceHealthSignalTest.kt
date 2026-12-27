package io.github.lakie.treadmill.control

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServiceHealthSignalTest {
    /** Тік сервісу раз на секунду; повертає момент сигналу або null. */
    private fun run(s: ServiceHealthSignal, fromMs: Long, toMs: Long, linkOpen: (Long) -> Boolean = { true }): Long? {
        var t = fromMs
        while (t <= toMs) {
            if (s.onBroadcast(t, linkOpen(t))) return t
            t += 1_000
        }
        return null
    }

    @Test
    fun `an open link broadcasting for 20 s gives a single healthy signal`() {
        val s = ServiceHealthSignal(1085, alreadySentFor = 1084)
        assertEquals(20_000L, run(s, 0, 60_000))
        assertTrue(s.sent)
        assertEquals(null, run(s, 61_000, 200_000), "лише один раз")
    }

    @Test
    fun `a service crashing in a loop never says healthy`() {
        // Кожен рестарт процесу — новий екземпляр (у prefs нічого не записано); живе 15 с.
        var t = 0L
        repeat(30) {
            val s = ServiceHealthSignal(1085, alreadySentFor = 1084)
            assertEquals(null, run(s, t, t + 15_000), "рестарт $it")
            t += 15_000 + 3_000 // перезапуск Android
        }
    }

    @Test
    fun `a closed link or a stalled broadcast restarts the count`() {
        val s = ServiceHealthSignal(1085, alreadySentFor = null)
        assertEquals(null, run(s, 0, 15_000))
        assertEquals(null, run(s, 16_000, 16_000) { false }, "порт закрився")
        assertEquals(null, run(s, 17_000, 30_000))
        assertEquals(37_000L, run(s, 31_000, 40_000), "відлік з 17 с")

        val g = ServiceHealthSignal(1085, alreadySentFor = null)
        assertEquals(null, run(g, 0, 15_000))
        assertEquals(null, run(g, 25_000, 40_000), "перерва 10 с у розсилці — відлік з 25 с")
        assertEquals(45_000L, run(g, 41_000, 50_000))
    }

    @Test
    fun `no link at all means no signal, and an already confirmed version stays quiet`() {
        assertEquals(null, run(ServiceHealthSignal(1085, null), 0, 300_000) { false })
        val done = ServiceHealthSignal(1085, alreadySentFor = 1085)
        assertFalse(!done.sent)
        assertEquals(null, run(done, 0, 300_000))
    }
}
