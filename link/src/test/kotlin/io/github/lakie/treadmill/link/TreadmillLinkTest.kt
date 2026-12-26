package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.Commands
import io.github.lakie.treadmill.protocol.TreadmillLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TreadmillLinkTest {

    private fun allowAll(vararg packages: String) = object : ExternalPolicy {
        override fun canControl(packageName: String) = packageName in packages
        override fun canStart(packageName: String) = packageName in packages
    }

    private fun startByKeypad(sim: Sim) {
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING }, "полотно не поїхало: ${sim.snapshot()}")
    }

    @Test
    fun `connection - LOST before frames, CONNECTED with frames, STALE and LOST after the cable is cut`() {
        val sim = Sim()
        assertEquals(Connection.LOST, sim.snapshot().connection)
        assertEquals(Motion.UNKNOWN, sim.snapshot().motion)
        sim.run(500)
        assertEquals(Connection.CONNECTED, sim.snapshot().connection)
        assertEquals(Motion.IDLE, sim.snapshot().motion)
        sim.cableConnected = false
        sim.run(800)
        assertEquals(Connection.STALE, sim.snapshot().connection)
        assertEquals(Motion.UNKNOWN, sim.snapshot().motion)
        sim.run(3_000)
        assertEquals(Connection.LOST, sim.snapshot().connection)
        sim.cableConnected = true
        sim.run(600)
        assertEquals(Connection.CONNECTED, sim.snapshot().connection)
        assertEquals(Motion.IDLE, sim.snapshot().motion)
    }

    @Test
    fun `motion follows the keypad - countdown, moving, braking, idle`() {
        val sim = Sim()
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(1_000) { it.motion == Motion.COUNTDOWN })
        assertTrue(sim.runUntil(5_000) { it.motion == Motion.MOVING })
        sim.treadmill.pressSpeedPreset(50)
        sim.run(1_000)
        sim.treadmill.pressStop()
        assertTrue(sim.runUntil(1_000) { it.motion == Motion.BRAKING })
        assertTrue(sim.runUntil(10_000) { it.motion == Motion.IDLE })
        assertEquals(0, sim.stopFramesSent(), "кнопка Стоп — не наш STOP")
    }

    @Test
    fun `idle traffic - every frame is CMD 0 mirroring the keypad`() {
        val sim = Sim()
        startByKeypad(sim)
        sim.treadmill.pressSpeedPreset(40)
        sim.run(1_000)
        assertTrue(sim.sent.all { it.command == CommandCode.NONE })
        assertEquals(40, sim.sent.last().speedTenthsKmh)
    }

    @Test
    fun `start sequence - START, countdown, SET_SPEED, SET_INCLINE, each command exactly 2 frames`() {
        val sim = Sim()
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.LocalUi, 40, 3))
        assertTrue(sim.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE }, "${sim.snapshot()}")
        sim.run(500)
        assertEquals(40, sim.treadmill.speedTenthsKmh)
        assertEquals(3, sim.treadmill.inclinePercent)
        val codes = sim.sent.map { it.command }
        val runs = codes.fold(mutableListOf<Pair<CommandCode?, Int>>()) { acc, c ->
            if (acc.isNotEmpty() && acc.last().first == c) acc[acc.size - 1] = c to acc.last().second + 1 else acc += c to 1
            acc
        }.filter { it.first != CommandCode.NONE }
        assertEquals(
            listOf(CommandCode.START to 2, CommandCode.SET_SPEED to 2, CommandCode.SET_INCLINE to 2),
            runs,
        )
        assertEquals(0, sim.stopFramesSent())
    }

    @Test
    fun `start sequence clamps to profile limits`() {
        val sim = Sim()
        sim.link.setLimits(TreadmillLimits(10, 60, 0, 5))
        sim.run(500)
        sim.link.start(ControlSource.LocalUi, 150, 12)
        assertTrue(sim.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        assertEquals(60, sim.treadmill.speedTenthsKmh)
        assertEquals(5, sim.treadmill.inclinePercent)
    }

    @Test
    fun `start is rejected without link, while moving and while another sequence runs`() {
        val sim = Sim()
        assertEquals(CommandResult.REJECTED_NO_LINK, sim.link.start(ControlSource.LocalUi, 40))
        startByKeypad(sim)
        assertEquals(CommandResult.REJECTED_NOT_IDLE, sim.link.start(ControlSource.LocalUi, 40))
        val idle = Sim()
        idle.run(500)
        assertEquals(CommandResult.REJECTED_NOT_MOVING, idle.link.setSpeed(ControlSource.LocalUi, 40))
    }

    @Test
    fun `keypad stop during countdown aborts the sequence without our STOP`() {
        val sim = Sim()
        sim.run(500)
        sim.link.start(ControlSource.LocalUi, 50, 3)
        assertTrue(sim.runUntil(2_000) { it.startSequence.phase == StartPhase.COUNTDOWN }, "1: ${sim.snapshot()}")
        // Обидва кадри START уже передано (див. ризик «стоп між двома кадрами START» у звіті).
        sim.run(400)
        sim.treadmill.pressStop()
        assertTrue(sim.runUntil(2_000) { it.startSequence.phase == StartPhase.ABORTED }, "2: ${sim.snapshot()}")
        assertEquals(AbortReason.KEYPAD, sim.snapshot().startSequence.abortReason)
        sim.run(6_000)
        assertEquals(0, sim.stopFramesSent())
        assertFalse(sim.sent.any { it.command == CommandCode.SET_SPEED }, "після переривання — жодної команди швидкості")
    }

    @Test
    fun `link loss during the sequence aborts it, sends no STOP and the belt keeps going`() {
        val sim = Sim()
        sim.run(500)
        sim.link.start(ControlSource.LocalUi, 50)
        assertTrue(sim.runUntil(3_000) { it.startSequence.phase == StartPhase.COUNTDOWN })
        sim.cableConnected = false
        sim.run(5_000)
        assertEquals(StartPhase.ABORTED, sim.snapshot().startSequence.phase)
        assertEquals(AbortReason.LINK_LOST, sim.snapshot().startSequence.abortReason)
        assertEquals(0, sim.stopFramesSent())
        assertEquals(VirtualTreadmill.Phase.RUNNING, sim.treadmill.phase, "полотно лишається як було")
    }

    @Test
    fun `stop from the screen sends STOP twice and the belt brakes, program may not stop`() {
        val sim = Sim()
        startByKeypad(sim)
        assertEquals(CommandResult.REJECTED_NOT_ALLOWED, sim.link.stop(ControlSource.Program))
        assertEquals(CommandResult.REJECTED_NOT_ALLOWED, sim.link.stop(ControlSource.External("x.y")))
        assertEquals(0, sim.stopFramesSent())
        assertEquals(CommandResult.ACCEPTED, sim.link.stop(ControlSource.LocalUi))
        assertTrue(sim.runUntil(10_000) { it.motion == Motion.IDLE })
        assertEquals(2, sim.stopFramesSent())
        assertTrue(sim.sent.indexOfFirst { it.command == CommandCode.STOP }.let { sim.sent[it + 1].command == CommandCode.STOP })
    }

    @Test
    fun `arbiter - program controls, keypad change pauses it, resume returns control, external is busy`() {
        val sim = Sim(TreadmillLink(policy = allowAll("com.kinomap")))
        startByKeypad(sim)
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.Program, 50))
        sim.run(1_000)
        assertEquals(50, sim.treadmill.speedTenthsKmh)
        assertEquals(CommandResult.REJECTED_BUSY, sim.link.setSpeed(ControlSource.External("com.kinomap"), 60))
        sim.treadmill.pressSpeedPreset(80)
        sim.run(500)
        assertTrue(sim.snapshot().automaticPaused)
        assertEquals(CommandResult.REJECTED_PAUSED, sim.link.setSpeed(ControlSource.Program, 60))
        assertTrue(sim.link.resume(ControlSource.Program))
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.Program, 60))
        sim.run(1_000)
        assertEquals(60, sim.treadmill.speedTenthsKmh)
        sim.link.release(ControlSource.Program)
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.External("com.kinomap"), 70))
        assertEquals(CommandResult.REJECTED_NOT_ALLOWED, sim.link.setSpeed(ControlSource.External("other.app"), 70))
    }

    @Test
    fun `local UI change pauses the program`() {
        val sim = Sim()
        startByKeypad(sim)
        sim.link.setSpeed(ControlSource.Program, 50)
        sim.run(600)
        sim.link.setSpeed(ControlSource.LocalUi, 45)
        assertTrue(sim.snapshot().automaticPaused)
        sim.run(600)
        assertEquals(45, sim.treadmill.speedTenthsKmh)
    }

    @Test
    fun `external start needs the start permission and is blocked after the key was pulled`() {
        val sim = Sim(TreadmillLink(policy = allowAll("com.kinomap")))
        sim.run(500)
        assertEquals(CommandResult.REJECTED_NOT_ALLOWED, sim.link.start(ControlSource.External("other.app"), 40))
        sim.treadmill.pullKey()
        sim.run(500)
        assertTrue(sim.snapshot().keyRemovedSinceIdle)
        assertEquals(CommandResult.REJECTED_KEY_REMOVED, sim.link.start(ControlSource.External("com.kinomap"), 40))
        sim.treadmill.insertKey()
        startByKeypad(sim)
        sim.treadmill.pressStop()
        assertTrue(sim.runUntil(10_000) { it.motion == Motion.IDLE })
        assertFalse(sim.snapshot().keyRemovedSinceIdle)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.External("com.kinomap"), 40))
        assertTrue(sim.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
    }

    @Test
    fun `prepareForUpdate stops transmission without STOP, the belt keeps moving`() {
        val sim = Sim()
        startByKeypad(sim)
        sim.link.setSpeed(ControlSource.LocalUi, 40)
        sim.link.prepareForUpdate()
        val sentBefore = sim.sent.size
        sim.run(3_000)
        assertEquals(sentBefore, sim.sent.size, "після prepareForUpdate — жодного кадру")
        assertNull(sim.link.nextTxFrame(sim.now))
        assertEquals(0, sim.stopFramesSent())
        assertEquals(VirtualTreadmill.Phase.RUNNING, sim.treadmill.phase)
        assertEquals(CommandResult.REJECTED_CLOSED, sim.link.stop(ControlSource.LocalUi))
    }

    @Test
    fun `safe for update only after 3 s of idle with valid frames`() {
        val sim = Sim()
        sim.run(1_000)
        assertFalse(sim.snapshot().safeForUpdate)
        sim.run(3_000)
        assertTrue(sim.snapshot().safeForUpdate)
        sim.treadmill.pressStart()
        sim.run(300)
        assertFalse(sim.snapshot().safeForUpdate)
        sim.cableConnected = false
        sim.run(1_000)
        assertFalse(sim.snapshot().safeForUpdate)
    }

    @Test
    fun `idle frame of a fresh link is all zeros`() {
        assertEquals(Commands.idle().encode().toList(), TreadmillLink().nextTxFrame(0)!!.toList())
    }
}
