package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PresetHighlightTest {
    private var now = 0L
    private val h = PresetHighlight { now }

    @Test
    fun `a tap selects the preset at once and it stays while the treadmill holds the value`() {
        h.onTap(60, 50)
        assertEquals(60, h.selected(Belt.MOVING, 50), "оптимістично до кадру")
        assertEquals(60, h.selected(Belt.MOVING, 60))
        now += 10_000
        assertEquals(60, h.selected(Belt.MOVING, 60))
    }

    @Test
    fun `a physical preset during the pending window wins - the frame is the truth`() {
        h.onTap(60, 50)
        now += 500
        assertEquals(80, h.selected(Belt.MOVING, 80), "панель «8» до підтвердження")
        h.onTap(60, 50)
        assertEquals(60, h.selected(Belt.MOVING, 60))
        assertEquals(80, h.selected(Belt.MOVING, 80), "і після підтвердження")
    }

    @Test
    fun `steps leave and reach presets by the frame value`() {
        assertEquals(50, h.selected(Belt.MOVING, 50))
        assertEquals(51, h.selected(Belt.MOVING, 51))
        assertEquals(60, h.selected(Belt.MOVING, 60))
    }

    @Test
    fun `a refused command or 2 s without a change falls back to the frame`() {
        h.onTap(100, 50)
        h.onError()
        assertEquals(50, h.selected(Belt.MOVING, 50))
        h.onTap(100, 50)
        now += PresetHighlight.PENDING_MS - 1
        assertEquals(100, h.selected(Belt.MOVING, 50))
        now += 1
        assertEquals(50, h.selected(Belt.MOVING, 50))
    }

    @Test
    fun `a profile limit cut shows the value the treadmill set`() {
        h.onTap(100, 50)
        assertEquals(80, h.selected(Belt.MOVING, 80))
    }

    @Test
    fun `nothing is selected outside of motion`() {
        assertNull(h.selected(Belt.COUNTDOWN, 3))
        assertNull(h.selected(Belt.BRAKING, 60))
        assertNull(h.selected(Belt.IDLE, 0))
        assertEquals(0, h.selected(Belt.MOVING, 0), "нахил 0 під час руху — «0» вибрано")
    }
}
