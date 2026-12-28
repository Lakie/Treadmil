package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoUpdatePolicyTest {
    private val calm = ConsoleActivity(sessionActive = false, programActive = false, idleMillis = 20 * 60_000L)
    private val ok = AutoConditions(deviceOwner = true, enabled = true, window = InstallWindow.DEFAULT, minuteOfDay = 3 * 60, gate = TreadmillGate.SAFE_IDLE, console = calm)

    private fun reason(c: AutoConditions) = (AutoUpdatePolicy.decide(c) as? AutoDecision.Postponed)?.reason

    @Test
    fun `all conditions together - allowed`() {
        assertEquals(AutoDecision.Allowed, AutoUpdatePolicy.decide(ok))
    }

    @Test
    fun `each broken condition alone postpones with its own reason`() {
        assertEquals("агент не власник пристрою", reason(ok.copy(deviceOwner = false)))
        assertEquals("автооновлення вимкнено", reason(ok.copy(enabled = false)))
        assertEquals("поза вікном 02:00–05:00", reason(ok.copy(minuteOfDay = 5 * 60)))
        assertEquals("поза вікном 02:00–05:00", reason(ok.copy(minuteOfDay = 1 * 60 + 59)))
        assertEquals("полотно рухалось або стан доріжки невідомий", reason(ok.copy(gate = TreadmillGate.BUSY)))
        assertEquals("немає кадрів доріжки — спокій полотна не підтверджено", reason(ok.copy(gate = TreadmillGate.NO_FRAMES)))
        assertEquals("консоль не відповідає", reason(ok.copy(console = null)))
        assertEquals("було тренування", reason(ok.copy(console = calm.copy(sessionActive = true))))
        assertEquals("іде програма", reason(ok.copy(console = calm.copy(programActive = true))))
        assertEquals("іде маршрут", reason(ok.copy(console = calm.copy(blocker = "іде маршрут"))))
        assertEquals("дотик до екрана 14 хв тому (потрібно ≥ 15)", reason(ok.copy(console = calm.copy(idleMillis = 15 * 60_000L - 1))))
        assertNull(reason(ok.copy(console = calm.copy(idleMillis = 15 * 60_000L))))
    }

    @Test
    fun `window - borders, across midnight, empty`() {
        val w = InstallWindow.DEFAULT
        assertTrue(2 * 60 in w)
        assertTrue(5 * 60 - 1 in w)
        assertFalse(5 * 60 in w)
        val night = InstallWindow(23 * 60, 4 * 60)
        assertTrue(23 * 60 + 30 in night && 0 in night && 3 * 60 + 59 in night)
        assertFalse(12 * 60 in night || 4 * 60 in night)
        assertFalse(0 in InstallWindow(60, 60))
        assertEquals(150, InstallWindow.parse("02:30"))
        assertNull(InstallWindow.parse("25:00"))
        assertEquals("23:00–04:00", night.label())
    }
}
