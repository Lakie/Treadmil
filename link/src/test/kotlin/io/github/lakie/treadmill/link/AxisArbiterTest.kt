package io.github.lakie.treadmill.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Осі автоматичного джерела (віртуальний маршрут, docs/dev/virtual-routes.md): програма, що керує
 * лише нахилом, не стає на паузу від зміни швидкості людиною — і стає від зміни нахилу. Програма зі
 * START (обидві осі) і сторонній застосунок поводяться як раніше.
 */
class AxisArbiterTest {
    private val allowAll = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }

    private fun startByKeypad(sim: Sim) {
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING }, "полотно не поїхало: ${sim.snapshot()}")
    }

    @Test
    fun `incline-only program is not paused by a keypad speed change, but is by a keypad incline change`() {
        val sim = Sim()
        startByKeypad(sim)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 2))
        sim.run(1_500)
        assertEquals(2, sim.treadmill.inclinePercent)
        assertEquals(setOf(Axis.INCLINE), sim.link.arbiterState().axes)

        sim.treadmill.pressSpeedPreset(60)
        sim.run(600)
        assertFalse(sim.snapshot().automaticPaused, "зміна швидкості людиною — не пауза для маршруту")
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 3))
        sim.run(1_500)
        assertEquals(3, sim.treadmill.inclinePercent)
        assertEquals(60, sim.treadmill.speedTenthsKmh, "швидкість — як поставила людина")

        sim.treadmill.pressInclinePreset(6)
        sim.run(600)
        assertTrue(sim.snapshot().automaticPaused)
        assertEquals(CommandResult.REJECTED_PAUSED, sim.link.setIncline(ControlSource.Program, 4))
        sim.run(1_000)
        assertEquals(6, sim.treadmill.inclinePercent)
        sim.link.resumeAutomatic()
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 5))
        sim.run(1_500)
        assertEquals(5, sim.treadmill.inclinePercent)
        assertEquals(0, sim.stopFramesSent())
    }

    @Test
    fun `local UI speed change does not pause or drop an incline-only program, UI incline change does`() {
        val sim = Sim()
        startByKeypad(sim)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 4))
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 55))
        assertFalse(sim.snapshot().automaticPaused)
        sim.run(2_000)
        assertEquals(4, sim.treadmill.inclinePercent, "команду нахилу маршруту не викинуто")
        assertEquals(55, sim.treadmill.speedTenthsKmh)

        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 1))
        assertTrue(sim.snapshot().automaticPaused)
        assertEquals(CommandResult.REJECTED_PAUSED, sim.link.setIncline(ControlSource.Program, 5))
        assertEquals(0, sim.stopFramesSent())
    }

    @Test
    fun `program that started the belt controls both axes - a speed change pauses it as before`() {
        val sim = Sim()
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.Program, 50, 2))
        assertTrue(sim.runUntil(10_000) { it.motion == Motion.MOVING && it.startSequence.phase == StartPhase.DONE })
        assertEquals(Axis.ALL, sim.link.arbiterState().axes)
        sim.treadmill.pressSpeedPreset(40)
        sim.run(600)
        assertTrue(sim.snapshot().automaticPaused)
    }

    @Test
    fun `a program that later also sets speed gains the speed axis`() {
        val sim = Sim()
        startByKeypad(sim)
        sim.link.setIncline(ControlSource.Program, 2)
        sim.link.setSpeed(ControlSource.Program, 50)
        sim.run(1_500)
        assertEquals(Axis.ALL, sim.link.arbiterState().axes)
        sim.treadmill.pressSpeedPreset(60)
        sim.run(600)
        assertTrue(sim.snapshot().automaticPaused)
    }

    @Test
    fun `external app is paused by any manual change, its axes are not narrowed`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        startByKeypad(sim)
        val app = ControlSource.External("com.kinomap")
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(app, 2))
        sim.run(1_000)
        sim.treadmill.pressSpeedPreset(60)
        sim.run(600)
        assertTrue(sim.snapshot().automaticPaused)
    }

    @Test
    fun `release clears the axes, the next source starts from none`() {
        val sim = Sim()
        startByKeypad(sim)
        sim.link.setIncline(ControlSource.Program, 2)
        sim.link.setSpeed(ControlSource.Program, 50)
        sim.link.release(ControlSource.Program)
        sim.link.setIncline(ControlSource.Program, 3)
        assertEquals(setOf(Axis.INCLINE), sim.link.arbiterState().axes)
    }

    @Test
    fun `restored arbiter state defaults to both axes - the old, cautious behaviour`() {
        val state = ArbiterState(ControlSource.Program, paused = false, hold = false)
        assertEquals(Axis.ALL, state.axes)
        val link = TreadmillLink(arbiterState = state)
        assertEquals(Axis.ALL, link.arbiterState().axes)
    }
}
