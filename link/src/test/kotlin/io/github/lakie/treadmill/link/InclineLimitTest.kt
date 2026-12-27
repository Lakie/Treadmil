package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.TreadmillLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R804, справжня доріжка: нахил піднято кнопкою доріжки до 6, пресет «3» на планшеті → доріжка
 * в 0. Причина — активний профіль з лімітом нахилу 0: лінк обрізав 3 до 0 і слав SET_INCLINE 0.
 */
class InclineLimitTest {
    private fun runningAtIncline(limits: TreadmillLimits? = null, incline: Int = 6): Sim {
        val sim = Sim()
        limits?.let(sim.link::setLimits)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING })
        sim.treadmill.pressInclinePreset(incline)
        sim.run(1_000)
        assertEquals(incline, sim.treadmill.inclinePercent)
        sim.sent.clear()
        return sim
    }

    private fun Sim.inclineFrames() = sent.filter { it.command == CommandCode.SET_INCLINE }.map { it.inclinePercent }

    private fun Sim.speedFrames() = sent.filter { it.command == CommandCode.SET_SPEED }

    @Test
    fun `physical incline 6, preset 3 from the screen sends 3`() {
        val sim = runningAtIncline()
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 3))
        sim.run(1_500)
        assertTrue(sim.inclineFrames().isNotEmpty())
        assertTrue(sim.inclineFrames().all { it == 3 }, "${sim.inclineFrames()}")
        assertEquals(3, sim.treadmill.inclinePercent)
    }

    @Test
    fun `profile incline limit 0 - presets 6 and 9 are refused, no frame with 0 ever goes out`() {
        val sim = runningAtIncline(TreadmillLimits(10, 220, 0, 0))
        listOf(6, 9).forEach { assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, sim.link.setIncline(ControlSource.LocalUi, it)) }
        sim.run(1_500)
        assertEquals(emptyList(), sim.inclineFrames())
        assertEquals(6, sim.treadmill.inclinePercent, "фізичний нахил лишився")
    }

    @Test
    fun `profile incline limit 0 - preset 3 from physical 6 lowers to exactly 3, not to 0`() {
        val sim = runningAtIncline(TreadmillLimits(10, 220, 0, 0))
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 3))
        sim.run(1_500)
        assertEquals(listOf(3), sim.inclineFrames().distinct(), "дотик «3» дає 3")
        assertEquals(3, sim.treadmill.inclinePercent)
    }

    @Test
    fun `explicit lowering is honoured even with a limit, raising stops at the limit`() {
        val sim = runningAtIncline(TreadmillLimits(10, 220, 0, 4), incline = 2)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 9), "вгору — до ліміту")
        sim.run(1_500)
        assertEquals(4, sim.treadmill.inclinePercent)
        assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, sim.link.setIncline(ControlSource.LocalUi, 6), "вже на ліміті")
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 0), "явне зниження")
        sim.run(1_500)
        assertEquals(0, sim.treadmill.inclinePercent)
    }

    @Test
    fun `a limit below the physical incline never lowers it on an upward tap`() {
        val sim = runningAtIncline(TreadmillLimits(10, 220, 0, 3), incline = 6)
        assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, sim.link.setIncline(ControlSource.LocalUi, 9))
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 2), "явне зниження в межах ліміту")
        sim.run(1_500)
        assertEquals(listOf(2), sim.inclineFrames().distinct())
    }

    @Test
    fun `SET_SPEED carries the current physical incline, not 0 or the limit`() {
        val sim = runningAtIncline(TreadmillLimits(10, 220, 0, 0))
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 50))
        sim.run(1_500)
        assertTrue(sim.speedFrames().isNotEmpty())
        assertTrue(sim.speedFrames().all { it.inclinePercent == 6 && it.speedTenthsKmh == 50 }, "${sim.speedFrames()}")
        assertEquals(6, sim.treadmill.inclinePercent)
    }

    @Test
    fun `the same rule for speed - a limit below the physical speed is refused, not applied`() {
        val sim = runningAtIncline()
        sim.treadmill.pressSpeedPreset(80)
        sim.run(1_000)
        sim.link.setLimits(TreadmillLimits(10, 60, 0, 15))
        sim.sent.clear()
        assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, sim.link.setSpeed(ControlSource.LocalUi, 100))
        sim.run(1_000)
        assertEquals(emptyList(), sim.speedFrames())
        assertEquals(80, sim.treadmill.speedTenthsKmh)
    }

    @Test
    fun `a downward step above the limit is honoured, not refused`() {
        val sim = runningAtIncline(TreadmillLimits(10, 220, 0, 3), incline = 6)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 5), "«▼» з 6 при ліміті 3")
        sim.run(1_500)
        assertEquals(listOf(5), sim.inclineFrames().distinct())
        assertEquals(5, sim.treadmill.inclinePercent)
    }

    @Test
    fun `a downward speed step above the limit is honoured`() {
        val sim = runningAtIncline()
        sim.treadmill.pressSpeedPreset(80)
        sim.run(1_000)
        sim.link.setLimits(TreadmillLimits(10, 60, 0, 15))
        sim.sent.clear()
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 79), "«−» з 8,0 при ліміті 6,0")
        sim.run(1_500)
        assertEquals(listOf(79), sim.speedFrames().map { it.speedTenthsKmh }.distinct())
        assertEquals(79, sim.treadmill.speedTenthsKmh)
    }
}
