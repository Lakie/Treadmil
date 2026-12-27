package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals

class HealthSignalLogTest {
    private val pending = PendingInstall("io.github.lakie.treadmill", 1110, 1102, null, 0L)

    @Test
    fun `the first signal is logged plainly, the late one from the service says the version is already counted`() {
        assertEquals("сигнал «здорова» 1110 (консоль)", HealthSignalLog.line(1110, "консоль", pending))
        assertEquals("сигнал «здорова» 1110 (сервіс) — версію вже зараховано", HealthSignalLog.line(1110, "сервіс", null))
    }

    @Test
    fun `a signal about another version is logged too`() {
        assertEquals("сигнал «здорова» 1102 (сервіс) — очікуємо 1110, сигнал не про неї", HealthSignalLog.line(1102, "сервіс", pending))
    }
}
