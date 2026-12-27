package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.Protocol
import io.github.lakie.treadmill.protocol.TreadmillLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 1: пріоритет клавіатури, переривання start(), ліміти профілю (Р3a),
 * гейт оновлення (Р7.4) у станах UNKNOWN / STALE / «кадрів немає» / подія.
 * Ці тести проходять — регресійні.
 */
class QaArbiterAndGateTest {
    private val kinomap = ControlSource.External("com.kinomap")
    private val allowAll = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }

    private fun startByKeypad(sim: Sim) {
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING }, "полотно не поїхало: ${sim.snapshot()}")
    }

    // ------------------------------------------------------------ Пріоритет клавіатури

    @Test
    fun `keypad incline change pauses the external source, its commands are refused until resume`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        startByKeypad(sim)
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(kinomap, 60))
        sim.run(1_000)
        sim.treadmill.pressInclinePreset(4)
        sim.run(500)
        assertTrue(sim.snapshot().automaticPaused)
        assertEquals(CommandResult.REJECTED_PAUSED, sim.link.setIncline(kinomap, 2))
        assertEquals(CommandResult.REJECTED_PAUSED, sim.link.setSpeed(kinomap, 70))
        assertFalse(sim.link.resume(ControlSource.Program), "resume від чужого джерела не діє")
        assertTrue(sim.snapshot().automaticPaused)
        sim.run(1_000)
        assertEquals(60, sim.treadmill.speedTenthsKmh)
        assertEquals(4, sim.treadmill.inclinePercent)
    }

    @Test
    fun `keypad speed button during SETTING_SPEED aborts the start sequence, no SET_INCLINE follows`() {
        val sim = Sim()
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.Program, 80, 5))
        assertTrue(sim.runUntil(8_000) { it.startSequence.phase == StartPhase.SETTING_SPEED })
        // Людина тисне кнопку раніше, ніж клавіатура застосує наш SET_SPEED.
        sim.treadmill.pressSpeedPreset(40)
        sim.run(3_000)
        val seq = sim.snapshot().startSequence
        assertEquals(StartPhase.ABORTED, seq.phase)
        assertEquals(AbortReason.KEYPAD, seq.abortReason)
        assertEquals(0, sim.sent.count { it.command == CommandCode.SET_INCLINE }, "після кнопки — жодного SET_INCLINE")
        assertEquals(0, sim.stopFramesSent())
        assertTrue(sim.snapshot().automaticPaused)
    }

    @Test
    fun `Cancel during the countdown is an explicit STOP, sequence aborted, no SET_SPEED afterwards`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(kinomap, 60))
        assertTrue(sim.runUntil(3_000) { it.startSequence.phase == StartPhase.COUNTDOWN })
        // Банер «Скасувати» — дія людини на нашому екрані.
        assertEquals(CommandResult.ACCEPTED, sim.link.stop(ControlSource.LocalUi))
        sim.run(6_000)
        assertEquals(AbortReason.STOP_REQUESTED, sim.snapshot().startSequence.abortReason)
        // Політика Судді (етап 1, доопрацювання): STOP — 1 кадр, повтор лише без луни 02/63.
        assertEquals(1, sim.stopFramesSent())
        assertEquals(0, sim.sent.count { it.command == CommandCode.SET_SPEED })
        assertEquals(VirtualTreadmill.Phase.IDLE, sim.treadmill.phase)
    }

    @Test
    fun `key pulled during the sequence aborts it with KEY_REMOVED and no STOP`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(kinomap, 60))
        assertTrue(sim.runUntil(3_000) { it.startSequence.phase == StartPhase.COUNTDOWN })
        sim.treadmill.pullKey()
        sim.run(3_000)
        assertEquals(AbortReason.KEY_REMOVED, sim.snapshot().startSequence.abortReason)
        assertEquals(0, sim.stopFramesSent())
        assertEquals(CommandResult.REJECTED_KEY_REMOVED, sim.link.start(kinomap, 60))
        // Людина біля консолі стартувати може (Р3a).
        sim.treadmill.insertKey()
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.LocalUi, 40))
    }

    @Test
    fun `start sequence times out without echo - aborted, nothing more is sent`() {
        val sim = Sim()
        sim.run(500)
        sim.treadmill.pullKey() // клавіатура не стартує: START без луни
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.LocalUi, 50))
        sim.run(5_000)
        assertEquals(AbortReason.TIMEOUT, sim.snapshot().startSequence.abortReason)
        assertEquals(listOf(CommandCode.START, CommandCode.START), sim.commandsSent())
    }

    // ------------------------------------------------------------ Ліміти профілю

    @Test
    fun `profile limits clamp every source except the keypad, wider profile cannot widen the default`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        sim.link.setLimits(TreadmillLimits(20, 80, 0, 5))
        startByKeypad(sim)
        sim.link.setSpeed(ControlSource.LocalUi, 200)
        sim.run(800)
        assertEquals(80, sim.treadmill.speedTenthsKmh)
        sim.link.resume(ControlSource.LocalUi)
        sim.link.setIncline(ControlSource.LocalUi, 12)
        sim.run(800)
        assertEquals(5, sim.treadmill.inclinePercent)
        // Кнопки клавіатури лімітам не підлягають.
        sim.treadmill.pressSpeedPreset(120)
        sim.run(500)
        assertEquals(120, sim.snapshot().status?.speedTenthsKmh)

        val wide = TreadmillLink()
        wide.setLimits(TreadmillLimits(1, 0xFFFF, 0, 0xFF))
        val sim2 = Sim(wide)
        startByKeypad(sim2)
        sim2.link.setSpeed(ControlSource.LocalUi, 999)
        sim2.run(800)
        assertEquals(TreadmillLimits.DEFAULT.maxSpeedTenthsKmh, sim2.treadmill.speedTenthsKmh)
        assertTrue(sim2.sent.all { it.speedTenthsKmh <= TreadmillLimits.DEFAULT.maxSpeedTenthsKmh })
    }

    @Test
    fun `start target speed below the profile minimum is raised to the minimum, never 0`() {
        val sim = Sim()
        sim.link.setLimits(TreadmillLimits(15, 60, 0, 3))
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.LocalUi, 0, 9))
        assertTrue(sim.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        assertEquals(15, sim.treadmill.speedTenthsKmh)
        assertEquals(3, sim.treadmill.inclinePercent)
    }

    // ------------------------------------------------------------ Гейт оновлення (Р7.4)

    @Test
    fun `gate - no frames at all is never safe`() {
        val link = TreadmillLink()
        val s = link.snapshot(10_000_000_000)
        assertNull(s.status)
        assertEquals(Connection.LOST, s.connection)
        assertEquals(Motion.UNKNOWN, s.motion)
        assertFalse(s.safeForUpdate)
    }

    @Test
    fun `gate - STALE and LOST after long idle are not safe, UNKNOWN motion is not safe`() {
        val sim = Sim()
        sim.run(5_000)
        assertTrue(sim.snapshot().safeForUpdate)
        sim.cableConnected = false
        sim.run(700)
        assertEquals(Connection.STALE, sim.snapshot().connection)
        assertFalse(sim.snapshot().safeForUpdate)
        sim.run(3_000)
        assertEquals(Connection.LOST, sim.snapshot().connection)
        assertEquals(Motion.UNKNOWN, sim.snapshot().motion)
        assertFalse(sim.snapshot().safeForUpdate)
        // Після LOST спокій рахується заново.
        sim.cableConnected = true
        sim.run(1_000)
        assertFalse(sim.snapshot().safeForUpdate)
        sim.run(3_000)
        assertTrue(sim.snapshot().safeForUpdate)
    }

    @Test
    fun `gate - countdown, moving, braking and the one-frame 02 event are not safe`() {
        val sim = Sim()
        sim.run(4_000)
        sim.treadmill.pressStart()
        val unsafeSeen = ArrayList<Motion>()
        sim.runUntil(6_000) { if (!it.safeForUpdate) unsafeSeen += it.motion; it.motion == Motion.MOVING }
        assertTrue(Motion.COUNTDOWN in unsafeSeen)
        assertFalse(sim.snapshot().safeForUpdate)
        sim.link.setSpeed(ControlSource.LocalUi, 20)
        sim.run(1_000)
        sim.treadmill.pressStop()
        var sawSafeWhileBraking = false
        sim.runUntil(10_000) {
            if (it.motion == Motion.BRAKING && it.safeForUpdate) sawSafeWhileBraking = true
            it.motion == Motion.IDLE
        }
        assertFalse(sawSafeWhileBraking)
        assertFalse(sim.snapshot().safeForUpdate, "щойно зупинились — ще не 3 с спокою")
        sim.run(3_500)
        assertTrue(sim.snapshot().safeForUpdate)
        // Кнопка «Стоп» у спокої: один кадр 02 — подія, не спокій.
        sim.treadmill.pressStop()
        assertTrue(sim.runUntil(500) { it.status?.eventCode == 2 })
        assertFalse(sim.snapshot().safeForUpdate)
    }

    @Test
    fun `gate - unknown event code while idle blocks the update, motion stays IDLE`() {
        val link = TreadmillLink()
        var t = 0L
        fun feed(eventCode: Int, count: Int) = repeat(count) {
            val f = ByteArray(Protocol.STATUS_FRAME_LENGTH)
            f[0] = Protocol.HEADER.toByte()
            f[5] = eventCode.toByte()
            f[15] = Protocol.xor(f, 0, 15).toByte()
            f.forEachIndexed { i, b -> link.onBytes(byteArrayOf(b), 0, 1, t + i * 5_000_000L) }
            t += 120_000_000L
        }
        feed(0, 40)
        assertTrue(link.snapshot(t).safeForUpdate)
        feed(0x40, 1)
        val s = link.snapshot(t)
        assertEquals(0x40, s.status?.eventCode)
        assertFalse(s.safeForUpdate)
        assertEquals(Motion.IDLE, s.motion)
    }

    @Test
    fun `gate - an active start sequence blocks the update even before the keypad reacts`() {
        val sim = Sim()
        sim.run(5_000)
        assertTrue(sim.snapshot().safeForUpdate)
        sim.link.start(ControlSource.LocalUi, 50)
        assertFalse(sim.snapshot().safeForUpdate)
    }
}
