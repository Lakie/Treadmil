package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Суддя, `TreadmillLink`: кадр SET_INCLINE несе швидкість, SET_SPEED — нахил. Маршрут робить крок
 * нахилу, поки людина знижує швидкість 12→6: якщо в SET_INCLINE піде швидкість з останнього кадру
 * стану (ще 12 або проміжна 10), доріжка може на ній застрягти. Має йти наша непідтверджена ціль
 * (6), а після кнопки доріжки — фактична швидкість після фільтра.
 */
class CarriedAxisTest {
    private fun running(speed: Int = 120, incline: Int = 2): Sim {
        val sim = Sim()
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING })
        sim.treadmill.pressSpeedPreset(speed)
        sim.treadmill.pressInclinePreset(incline)
        sim.run(1_500)
        assertEquals(speed, sim.treadmill.speedTenthsKmh)
        sim.sent.clear()
        return sim
    }

    private fun Sim.inclineFrames() = sent.filter { it.command == CommandCode.SET_INCLINE }

    private fun Sim.speedFrames() = sent.filter { it.command == CommandCode.SET_SPEED }

    @Test
    fun `12 to 6 from the screen, route step right away - SET_INCLINE carries 6 while the treadmill still shows 12`() {
        val sim = running()
        // Доріжка ще не виконала SET_SPEED (кадри стану показують 12): затримка виконання.
        sim.deliver = { it.command != CommandCode.SET_SPEED }
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 60))
        sim.run(500)
        assertEquals(120, sim.treadmill.speedTenthsKmh)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 3))
        sim.run(1_000)
        assertTrue(sim.inclineFrames().isNotEmpty())
        assertTrue(sim.inclineFrames().all { it.speedTenthsKmh == 60 }, "${sim.inclineFrames().map { it.speedTenthsKmh }}")
        assertEquals(3, sim.treadmill.inclinePercent)
    }

    @Test
    fun `once a status frame confirms our speed, SET_INCLINE carries the confirmed value`() {
        val sim = running()
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 60))
        sim.run(1_500)
        assertEquals(60, sim.treadmill.speedTenthsKmh)
        sim.sent.clear()
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 4))
        sim.run(1_000)
        assertTrue(sim.inclineFrames().isNotEmpty() && sim.inclineFrames().all { it.speedTenthsKmh == 60 })
    }

    @Test
    fun `keypad speed change after our SET_SPEED - our target is dropped, SET_INCLINE carries the keypad speed`() {
        val sim = running()
        sim.deliver = { it.command != CommandCode.SET_SPEED }
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 60))
        sim.run(500)
        sim.treadmill.pressSpeedPreset(80) // людина передумала — кнопкою доріжки
        sim.run(1_000)
        assertEquals(80, sim.treadmill.speedTenthsKmh)
        sim.sent.clear()
        sim.deliver = { true }
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 3))
        sim.run(1_000)
        assertTrue(sim.inclineFrames().isNotEmpty())
        assertTrue(sim.inclineFrames().all { it.speedTenthsKmh == 80 }, "${sim.inclineFrames().map { it.speedTenthsKmh }}")
        assertEquals(80, sim.treadmill.speedTenthsKmh)
    }

    @Test
    fun `mirror - SET_SPEED carries our unconfirmed incline target`() {
        val sim = running(incline = 2)
        sim.deliver = { it.command != CommandCode.SET_INCLINE }
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 6))
        sim.run(500)
        assertEquals(2, sim.treadmill.inclinePercent)
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 90))
        sim.run(1_000)
        assertTrue(sim.speedFrames().isNotEmpty())
        assertTrue(sim.speedFrames().all { it.inclinePercent == 6 }, "${sim.speedFrames().map { it.inclinePercent }}")
    }

    @Test
    fun `a single corrupted status frame is not carried - the filtered speed goes`() {
        val sim = running(speed = 100)
        // Без нашої цілі: кадр SET_INCLINE несе підтверджену швидкість 10,0, а не одиночний хибний кадр.
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.Program, 3))
        sim.run(1_000)
        assertTrue(sim.inclineFrames().all { it.speedTenthsKmh == 100 })
    }
}
