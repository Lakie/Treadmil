package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals

class GateClassifierTest {
    @Test
    fun `NO_FRAMES only when the port opened, read cleanly and stayed silent`() {
        assertEquals(TreadmillGate.NO_FRAMES, GateClassifier.classify(PortProbe(opened = true)))
    }

    @Test
    fun `every uncertainty is BUSY`() {
        val busy = listOf(
            PortProbe(opened = false), // EACCES, EBUSY, немає JNI
            PortProbe(opened = false, safeIdle = true),
            PortProbe(opened = true, readError = true),
            PortProbe(opened = true, readError = true, bytesRead = 0),
            PortProbe(opened = true, bytesRead = 500), // байти є, кадрів (спокою) не розібрано
            PortProbe(opened = true, bytesRead = 1),
            PortProbe(opened = true, readError = true, bytesRead = 500, safeIdle = true),
        )
        busy.forEach { assertEquals(TreadmillGate.BUSY, GateClassifier.classify(it), "$it") }
    }

    @Test
    fun `SAFE_IDLE only from valid frames`() {
        assertEquals(TreadmillGate.SAFE_IDLE, GateClassifier.classify(PortProbe(opened = true, bytesRead = 600, safeIdle = true)))
    }
}
