package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.TreadmillLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло): історія тренувань лише зі згоди (7d2089d). Обхід перевірки пакета й сертифіката,
 * розділення дозволів, відкликання, конкуренція з іншими запитами згоди.
 */
class QaHistoryAccessTest {
    private val ours = setOf("aa11", "aa22")
    private val fit = Caller(10_060, "com.example.fit", setOf("bb22"))
    private var clockMs = 0L
    private val shown = ArrayList<ConsentRequest>()
    private val grants = MemoryGrantStore()
    private val core = ControlCore(ours, grants, clock = { clockMs }, onConsentRequested = { shown += it })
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

    private fun allowed(c: Caller) = HistoryAccess.allowed(c, ours, grants)

    @Test
    fun `a grant is bound to the exact package and the exact certificate set`() {
        grants.grant(fit.packageName, fit.certSha256, Capability.HISTORY)
        assertTrue(allowed(fit))
        assertTrue(allowed(fit.copy(uid = 99_999)), "uid тут не перевіряється — це робить :app (getPackagesForUid)")
        val forgeries = listOf(
            fit.copy(certSha256 = setOf("bb22", "cc33")), // додатковий підпис
            fit.copy(certSha256 = setOf("cc33")),
            fit.copy(certSha256 = emptySet()),
            fit.copy(certSha256 = setOf("bb2")),
            fit.copy(certSha256 = setOf("bb22 ")),
            fit.copy(packageName = "com.example.fit2"),
            fit.copy(packageName = "com.example"),
            fit.copy(packageName = "com.example.fit|bb22"),
            fit.copy(packageName = "com.example.fit "),
            fit.copy(packageName = ""),
            Caller(10_061, "com.other", fit.certSha256), // той самий підпис, інший пакет
        )
        forgeries.forEach { assertFalse(allowed(it), it.toString()) }
    }

    @Test
    fun `own certificate means exactly our set - subset, superset and empty sets get nothing`() {
        assertTrue(allowed(Caller(1, "io.github.lakie.treadmill.x", ours)))
        assertFalse(allowed(Caller(1, "x", setOf("aa11"))), "лише частина наших сертифікатів")
        assertFalse(allowed(Caller(1, "x", ours + "ee55")), "наші плюс чужий")
        assertFalse(allowed(Caller(1, "x", emptySet())))
        assertFalse(HistoryAccess.allowed(Caller(1, "x", emptySet()), emptySet(), grants), "Signing не прочитав нічого — відмова")
        assertTrue(allowed(Caller(1, "x", emptySet(), hasSignaturePermission = true)), "signature-дозвіл адміністратора")
    }

    @Test
    fun `control and start grants never open the history, history never opens control or start`() {
        grants.grant(fit.packageName, fit.certSha256, Capability.CONTROL)
        grants.grant(fit.packageName, fit.certSha256, Capability.START)
        assertFalse(allowed(fit))
        assertFalse(core.hasHistoryAccess(fit))
        val other = Caller(10_070, "com.example.reader", setOf("dd44"))
        grants.grant(other.packageName, other.certSha256, Capability.HISTORY)
        run(1_500)
        val r = core.requestControl(other, ClientRole.UI, Any())
        assertEquals(ResultCode.NEEDS_CONSENT, r.code, "історія не дає токена керування")
        assertEquals(Capability.CONTROL, shown.last().capability)
    }

    @Test
    fun `history and control consents for one app are separate dialogs with separate answers`() {
        run(1_500)
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestControl(fit, ClientRole.EXTERNAL, Any()).code)
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestHistoryAccess(fit))
        assertEquals(listOf(Capability.CONTROL, Capability.HISTORY), shown.map { it.capability })
        assertNotEquals(shown[0].id, shown[1].id)
        // «Дозволити» на діалозі керування не відкриває історію.
        assertTrue(core.resolveConsent(shown[0].id, allow = true))
        assertFalse(core.hasHistoryAccess(fit))
        // «Відмовити» історії не ставить паузу на керування й навпаки.
        assertTrue(core.resolveConsent(shown[1].id, allow = false))
        assertEquals(ResultCode.OK, core.requestControl(fit, ClientRole.EXTERNAL, Any()).code)
        assertEquals(ResultCode.NOT_ALLOWED, core.requestHistoryAccess(fit))
    }

    @Test
    fun `a consent asked by the forged twin is shown with the twin certificate and grants only the twin`() {
        val twin = fit.copy(uid = 10_099, certSha256 = setOf("ff66"))
        run(1_500)
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestHistoryAccess(twin))
        assertEquals(setOf("ff66"), shown.single().certSha256)
        assertTrue(core.resolveConsent(shown.single().id, allow = true))
        assertTrue(core.hasHistoryAccess(twin))
        assertFalse(core.hasHistoryAccess(fit), "справжній fit не отримав нічого через двійника")
    }

    @Test
    fun `consent ids cannot be guessed or replayed`() {
        run(1_500)
        core.requestHistoryAccess(fit)
        val id = shown.single().id
        assertFalse(core.resolveConsent(id + 1, allow = true))
        assertFalse(core.resolveConsent(-1, allow = true))
        assertTrue(core.resolveConsent(id, allow = false))
        assertFalse(core.resolveConsent(id, allow = true), "повтор того самого id після відповіді")
        assertFalse(core.hasHistoryAccess(fit))
    }

    @Test
    fun `revocation - of any certificate of the package, at once, and the next request asks the human again`() {
        val second = fit.copy(certSha256 = setOf("bb22", "zz99"))
        grants.grant(fit.packageName, fit.certSha256, Capability.HISTORY)
        grants.grant(second.packageName, second.certSha256, Capability.HISTORY)
        grants.grant("com.untouched", setOf("11"), Capability.HISTORY)
        core.revoke(fit.packageName, Capability.HISTORY)
        assertFalse(core.hasHistoryAccess(fit))
        assertFalse(core.hasHistoryAccess(second))
        assertTrue(core.hasHistoryAccess(Caller(1, "com.untouched", setOf("11"))), "інший пакет не зачеплено")
        run(1_500)
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestHistoryAccess(fit), "після відкликання — знову діалог, без паузи відмови")
    }

    @Test
    fun `revoking control keeps the history, revoking history keeps control`() {
        listOf(Capability.CONTROL, Capability.HISTORY).forEach { grants.grant(fit.packageName, fit.certSha256, it) }
        core.revoke(fit.packageName, Capability.CONTROL)
        assertTrue(core.hasHistoryAccess(fit))
        grants.grant(fit.packageName, fit.certSha256, Capability.CONTROL)
        core.revoke(fit.packageName, Capability.HISTORY)
        assertEquals(setOf(Capability.CONTROL), grants.granted(fit.packageName, fit.certSha256))
    }

    @Test
    fun `a request while the belt moves never shows and never grants`() {
        run(1_500)
        val ui = Caller(1, "io.github.lakie.treadmill", ours)
        val token = core.requestControl(ui, ClientRole.UI, Any()).token
        assertEquals(ResultCode.OK, core.start(ui, token, 30, 0))
        run(6_000)
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, core.requestHistoryAccess(fit))
        assertEquals(emptyList(), shown)
        assertFalse(core.hasHistoryAccess(fit))
        assertEquals(emptyList(), core.releaseDeferredConsents(nowMs * 1_000_000), "під час руху не показуємо")
    }

    @Test
    fun `history spam from one app does not open more than one dialog`() {
        run(1_500)
        repeat(50) { core.requestHistoryAccess(fit) }
        assertEquals(1, shown.size)
        clockMs += ControlCore.CONSENT_RESHOW_MS
        repeat(50) { core.requestHistoryAccess(fit) }
        assertTrue(shown.size <= 2, "повторний показ — не частіше за паузу: ${shown.size}")
    }
}
