package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * QA (Ламайло), ретест BUG-10: граничні випадки [GateClassifier].
 * NO_FRAMES на dev = автовстановлення, тож він допустимий лише за «порт відкрився, читався без
 * помилок і за всю пробу не прийшло жодного байта». SAFE_IDLE — лише з валідних кадрів і без помилок.
 */
class QaGateClassifierTest {
    // Від'ємних лічильників не буває: SerialGate додає лише n > 0.
    private val byteCounts = listOf(0L, 1L, 15L, 16L, 17L, 600L, Long.MAX_VALUE)

    @Test
    fun `exhaustive table - NO_FRAMES and SAFE_IDLE only in their exact conditions, everything else BUSY`() {
        for (opened in listOf(false, true)) for (readError in listOf(false, true)) for (bytes in byteCounts) for (safe in listOf(false, true)) {
            val probe = PortProbe(opened = opened, readError = readError, bytesRead = bytes, safeIdle = safe)
            val expected = when {
                opened && !readError && bytes == 0L -> TreadmillGate.NO_FRAMES
                opened && !readError && bytes > 0 && safe -> TreadmillGate.SAFE_IDLE
                else -> TreadmillGate.BUSY
            }
            assertEquals(expected, GateClassifier.classify(probe), "$probe")
        }
    }

    @Test
    fun `one stray byte, less than a frame, is BUSY - not silence`() {
        assertEquals(TreadmillGate.BUSY, GateClassifier.classify(PortProbe(opened = true, bytesRead = 1)))
    }

    @Test
    fun `read error after bytes is BUSY even if the link had already reached safe idle`() {
        assertEquals(TreadmillGate.BUSY, GateClassifier.classify(PortProbe(opened = true, readError = true, bytesRead = 900, safeIdle = true)))
    }

    @Test
    fun `port opened but the very first read throws is BUSY, not silence`() {
        assertEquals(TreadmillGate.BUSY, GateClassifier.classify(PortProbe(opened = true, readError = true, bytesRead = 0)))
    }

    @Test
    fun `port that did not open is BUSY on every channel - no auto-install on dev`() {
        assertEquals(TreadmillGate.BUSY, GateClassifier.classify(PortProbe(opened = false)))
        assertEquals(TreadmillGate.BUSY, GateClassifier.classify(PortProbe(opened = false, bytesRead = 0, safeIdle = false)))
    }
}
