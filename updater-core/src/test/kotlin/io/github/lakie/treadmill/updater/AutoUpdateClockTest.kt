package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals

class AutoUpdateClockTest {
    private val calm = ConsoleActivity(sessionActive = false, programActive = false, idleMillis = 20 * 60_000L)
    private val ok = AutoConditions(deviceOwner = true, enabled = true, window = InstallWindow.DEFAULT, minuteOfDay = 3 * 60, gate = TreadmillGate.SAFE_IDLE, console = calm)

    @Test
    fun `clock without network time postpones the install even inside the window`() {
        assertEquals(AutoDecision.Allowed, AutoUpdatePolicy.decide(ok.copy(clockValid = true)))
        assertEquals(AutoDecision.Postponed("годинник не синхронізовано"), AutoUpdatePolicy.decide(ok.copy(clockValid = false)))
        // 2011-01-01 14:00 — поза вікном, але причина саме годинник: вікну тоді не можна вірити.
        assertEquals(AutoDecision.Postponed("годинник не синхронізовано"), AutoUpdatePolicy.decide(ok.copy(clockValid = false, minuteOfDay = 14 * 60)))
    }
}
