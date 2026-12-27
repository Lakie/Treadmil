package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Що лінк шле в порт без жодної команди (див. `docs/dev/service.md`, «Кадри без команди»):
 * кожні 200 мс порожній кадр `CMD = 0` (NONE). До першого кадру стану — нулі; далі — луна
 * поточної швидкості й нахилу з кадру клавіатури. Жодного START/STOP/SET_* без дії клієнта.
 */
class UnsolicitedTxTest {
    @Test
    fun `without commands only NONE frames go out - zeros before status, an echo of the treadmill after`() {
        val sim = Sim()
        sim.cableConnected = false
        sim.run(2_000)
        assertTrue(sim.sent.size >= 9, "кадри йдуть і в порожній порт")
        assertTrue(sim.sent.all { it.command == CommandCode.NONE && it.speedTenthsKmh == 0 && it.inclinePercent == 0 })
        sim.cableConnected = true
        sim.treadmill.pressStart()
        sim.run(20_000)
        sim.treadmill.pressStop()
        sim.run(20_000)
        assertEquals(emptyList(), sim.commandsSent(), "лише NONE, навіть коли полотно запускали й зупиняли кнопками")
        val moving = sim.sent.filter { it.speedTenthsKmh > 0 }
        assertTrue(moving.isNotEmpty(), "у русі NONE несе луну швидкості з кадру клавіатури")
    }
}
