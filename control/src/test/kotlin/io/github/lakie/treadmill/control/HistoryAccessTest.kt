package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.TreadmillLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Доступ сторонніх застосунків до історії — лише зі згоди на консолі (рішення замовника). */
class HistoryAccessTest {
    private val ours = setOf("aa11")
    private val garmin = Caller(10_002, "io.github.lakie.treadmill.garmin", ours)
    private val fit = Caller(10_060, "com.example.fit", setOf("bb22"))
    private val fakeFit = Caller(10_061, "com.example.fit", setOf("cc33"))
    private var clockMs = 0L
    private val shown = ArrayList<ConsentRequest>()
    private val deferred = ArrayList<ConsentRequest>()
    private val grants = MemoryGrantStore()
    private val core = ControlCore(ours, grants, clock = { clockMs }, onConsentRequested = { shown += it }, onConsentDeferred = { deferred += it })
    private val link = TreadmillLink(policy = core)
    private val treadmill = VirtualTreadmill()
    private var nowMs = 0L
    private var nextTx = 0L

    init {
        core.attach(link)
    }

    private fun run(ms: Long) {
        val end = nowMs + ms
        while (nowMs < end) {
            nowMs++
            clockMs = nowMs
            treadmill.drain(nowMs * 1_000_000) { link.onBytes(byteArrayOf(it.value), 0, 1, it.atNanos) }
            if (nowMs >= nextTx) {
                nextTx += 200
                link.nextTxFrame(nowMs * 1_000_000)?.let { treadmill.receive(it) }
            }
        }
    }

    @Test
    fun `our certificate reads history without a dialog`() {
        assertEquals(ResultCode.OK, core.requestHistoryAccess(garmin))
        assertTrue(core.hasHistoryAccess(garmin))
        assertTrue(core.hasHistoryAccess(Caller(10_070, "x.admin", setOf("zz"), hasSignaturePermission = true)))
        assertEquals(emptyList(), shown)
    }

    @Test
    fun `a third-party app reads nothing until the human allows it on the console`() {
        run(1_500)
        assertFalse(core.hasHistoryAccess(fit))
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestHistoryAccess(fit))
        assertEquals(Capability.HISTORY, shown.single().capability)
        assertFalse(core.hasHistoryAccess(fit), "запит — ще не дозвіл")
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestHistoryAccess(fit))
        assertEquals(1, shown.size, "повторний запит не відкриває другий діалог")
        assertTrue(core.resolveConsent(shown.single().id, allow = true))
        assertTrue(core.hasHistoryAccess(fit))
        assertEquals(ResultCode.OK, core.requestHistoryAccess(fit))
        assertFalse(core.hasHistoryAccess(fakeFit), "той самий пакет з іншим сертифікатом — ні")
        assertEquals(setOf(Capability.HISTORY), core.grantedPackages()[fit.packageName])
        assertFalse(core.canControl(fit.packageName), "історія не дає керування")
    }

    @Test
    fun `history consent is shown only at rest, refused requests wait out the cooldown`() {
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, core.requestHistoryAccess(fit), "без лінку стан полотна невідомий")
        assertEquals(emptyList(), shown)
        run(1_500)
        val pending = core.releaseDeferredConsents(nowMs * 1_000_000)
        assertEquals(Capability.HISTORY, pending.single().capability)
        assertTrue(core.resolveConsent(pending.single().id, allow = false))
        assertFalse(core.hasHistoryAccess(fit))
        assertEquals(ResultCode.NOT_ALLOWED, core.requestHistoryAccess(fit), "пауза після відмови")
        clockMs += ControlCore.DEFAULT_DENY_COOLDOWN_MS + 1
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestHistoryAccess(fit))
    }

    @Test
    fun `revoking takes the history away at once`() {
        grants.grant(fit.packageName, fit.certSha256, Capability.HISTORY)
        grants.grant(fit.packageName, fit.certSha256, Capability.CONTROL)
        assertTrue(core.hasHistoryAccess(fit))
        core.revoke(fit.packageName, Capability.HISTORY)
        assertFalse(core.hasHistoryAccess(fit))
        assertEquals(setOf(Capability.CONTROL), core.grantedPackages()[fit.packageName])
        grants.grant(fit.packageName, fit.certSha256, Capability.HISTORY)
        core.revokeAll(fit.packageName)
        assertFalse(core.hasHistoryAccess(fit))
    }

    @Test
    fun `the store check alone is what the link process answers the provider with`() {
        assertFalse(HistoryAccess.allowed(fit, ours, grants))
        assertFalse(HistoryAccess.allowed(Caller(1, "no.certs", emptySet()), emptySet(), grants), "без сертифіката — ні, навіть якщо наших теж немає")
        grants.grant(fit.packageName, fit.certSha256, Capability.HISTORY)
        assertTrue(HistoryAccess.allowed(fit, ours, grants))
        assertFalse(HistoryAccess.allowed(fakeFit, ours, grants))
        assertTrue(HistoryAccess.allowed(garmin, ours, grants))
    }
}
