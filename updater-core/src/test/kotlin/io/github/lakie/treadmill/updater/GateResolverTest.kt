package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals

class GateResolverTest {
    private var probes = 0
    private val silentProbe = { probes++; PortProbe(opened = true, bytesRead = 0) }
    private val view = ServiceGateView(treadmillPort = true, portOpen = true, portError = false, openForMs = 10_000, bytesSinceOpen = 5_000, safeForUpdate = false)

    @Test
    fun `while the service owns the port the agent never opens it`() {
        assertEquals(TreadmillGate.SAFE_IDLE, GateResolver.resolve(view.copy(safeForUpdate = true), silentProbe))
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(view, silentProbe))
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(view.copy(portOpen = false), silentProbe))
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(view.copy(portError = true, safeForUpdate = true), silentProbe))
        assertEquals(0, probes)
    }

    @Test
    fun `no frames only after the full probe time with not a single byte`() {
        assertEquals(TreadmillGate.NO_FRAMES, GateResolver.resolve(view.copy(bytesSinceOpen = 0), silentProbe))
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(view.copy(bytesSinceOpen = 0, openForMs = 4_499), silentProbe))
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(view.copy(bytesSinceOpen = 1), silentProbe), "кадри були, зв'язок зник — BUSY")
    }

    @Test
    fun `service unavailable or on the emulator - the agent probes the port itself`() {
        assertEquals(TreadmillGate.NO_FRAMES, GateResolver.resolve(null, silentProbe))
        assertEquals(TreadmillGate.NO_FRAMES, GateResolver.resolve(view.copy(treadmillPort = false, safeForUpdate = true), silentProbe))
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(null) { PortProbe(opened = false) })
        assertEquals(2, probes)
    }

    @Test
    fun `polling from the service never probes the port, emulator or no service means unknown`() {
        assertEquals(null, GateResolver.fromServiceOnly(null))
        assertEquals(null, GateResolver.fromServiceOnly(ServiceGateView(false, true, false, 10_000, 0, false)))
        assertEquals(TreadmillGate.SAFE_IDLE, GateResolver.fromServiceOnly(ServiceGateView(true, true, false, 10_000, 500, true)))
        assertEquals(TreadmillGate.BUSY, GateResolver.fromServiceOnly(ServiceGateView(true, true, false, 10_000, 500, false)))
    }
}
