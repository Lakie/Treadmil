package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.ArbiterState
import io.github.lakie.treadmill.link.ControlSource
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.StartPhase
import io.github.lakie.treadmill.link.TreadmillLink
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControlCoreTest {
    private val ours = setOf("aa11")
    private val ui = Caller(10_001, "io.github.lakie.treadmill", ours)
    private val updater = Caller(10_002, "io.github.lakie.treadmill.updater", ours)
    private val kino = Caller(10_050, "com.kinomap.app", setOf("bb22"))
    private val fakeKino = Caller(10_051, "com.kinomap.app", setOf("cc33"))

    /** Ядро + лінк + віртуальна доріжка у віртуальному часі (крок 1 мс, TX кожні 200 мс). */
    private class Rig(val core: ControlCore) {
        val link = TreadmillLink(policy = core)
        val treadmill = VirtualTreadmill()
        val sent = ArrayList<CommandFrame>()
        var nowMs = 0L
        private var nextTx = 0L
        val now get() = nowMs * 1_000_000L

        init {
            core.attach(link)
        }

        fun run(ms: Long) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs++
                treadmill.drain(now) { link.onBytes(byteArrayOf(it.value), 0, 1, it.atNanos) }
                if (nowMs >= nextTx) {
                    nextTx += 200
                    val bytes = link.nextTxFrame(now) ?: continue
                    sent += requireNotNull(CommandFrame.decode(bytes))
                    treadmill.receive(bytes)
                }
            }
        }

        fun runUntil(maxMs: Long, cond: () -> Boolean): Boolean {
            val end = nowMs + maxMs
            while (nowMs < end) {
                run(1)
                if (cond()) return true
            }
            return false
        }

        fun count(code: CommandCode) = sent.count { it.command == code }
        fun motion() = link.snapshot(now).motion
    }

    private val consentLog = ArrayList<ConsentRequest>()
    private var clockMs = 0L

    private fun core(grants: GrantStore = MemoryGrantStore()) =
        ControlCore(ours, grants, clock = { clockMs }, onConsentRequested = { consentLog += it })

    @Test
    fun `our signed app gets a token at once and its human STOP goes out`() {
        val rig = Rig(core())
        rig.run(500)
        val t = rig.core.requestControl(ui, ClientRole.UI, "ui-binder")
        assertEquals(ResultCode.OK, t.code)
        assertTrue(t.token > 0)
        assertEquals(ResultCode.OK, rig.core.start(ui, t.token, 50, 0))
        assertTrue(rig.runUntil(10_000) { rig.link.snapshot(rig.now).startSequence.phase == StartPhase.DONE })
        assertEquals(ResultCode.OK, rig.core.stop(ui, t.token))
        rig.run(1_000)
        assertEquals(1, rig.count(CommandCode.STOP))
        assertTrue(consentLog.isEmpty())
    }

    @Test
    fun `a third party needs consent for control, asked once, and the grant is bound to the certificate`() {
        val grants = MemoryGrantStore()
        val core = Rig(core(grants)).apply { run(500) }.core // діалог — лише коли полотно стоїть
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestControl(kino, ClientRole.UI, "k").code)
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestControl(kino, ClientRole.UI, "k").code)
        assertEquals(1, consentLog.size, "той самий запит — один діалог")
        assertEquals(Capability.CONTROL, consentLog[0].capability)
        assertTrue(core.resolveConsent(consentLog[0].id, allow = true))
        val t = core.requestControl(kino, ClientRole.UI, "k")
        assertEquals(ResultCode.OK, t.code)
        assertEquals(listOf("com.kinomap.app" to ClientRole.EXTERNAL), core.activeClients(), "сторонній не може назватися UI")
        // Той самий пакет з іншим підписом — інший застосунок.
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestControl(fakeKino, ClientRole.EXTERNAL, "f").code)
        assertEquals(2, consentLog.size)
    }

    @Test
    fun `first start of a third party asks for the start permission and sends nothing until a new start after consent`() {
        val rig = Rig(core())
        rig.run(500)
        assertEquals(ResultCode.NEEDS_CONSENT, rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        rig.core.resolveConsent(consentLog.last().id, allow = true)
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.NEEDS_CONSENT, rig.core.start(kino, t, 60, 0))
        assertEquals(Capability.START, consentLog.last().capability)
        rig.run(3_000)
        assertEquals(0, rig.count(CommandCode.START), "згода не запускає полотно сама")
        rig.core.resolveConsent(consentLog.last().id, allow = true)
        rig.run(1_000)
        assertEquals(0, rig.count(CommandCode.START), "і після згоди — лише новий start від застосунку")
        assertEquals(ResultCode.OK, rig.core.start(kino, t, 60, 0))
        assertTrue(rig.runUntil(10_000) { rig.link.snapshot(rig.now).startSequence.phase == StartPhase.DONE })
        assertEquals(1, rig.count(CommandCode.START))
    }

    @Test
    fun `denied consent is not asked again during the cool-down`() {
        val core = Rig(core()).apply { run(500) }.core
        core.requestControl(kino, ClientRole.EXTERNAL, "k")
        core.resolveConsent(consentLog.single().id, allow = false)
        assertEquals(ResultCode.NOT_ALLOWED, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(1, consentLog.size)
        clockMs += ControlCore.DEFAULT_DENY_COOLDOWN_MS + 1
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(2, consentLog.size)
    }

    @Test
    fun `a token is bound to the uid that got it`() {
        val core = core()
        val t = core.requestControl(ui, ClientRole.UI, "ui").token
        val thief = ui.copy(uid = 10_099, packageName = "com.evil")
        assertEquals(ResultCode.INVALID_TOKEN, core.stop(thief, t))
        assertEquals(ResultCode.INVALID_TOKEN, core.setSpeed(thief, t, 100))
        assertEquals(ResultCode.INVALID_TOKEN, core.releaseControl(thief, t))
    }

    @Test
    fun `the training program cannot send STOP`() {
        val rig = Rig(core())
        rig.run(500)
        val t = rig.core.requestControl(ui, ClientRole.PROGRAM, "p").token
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.stop(ui, t))
        rig.run(1_000)
        assertEquals(0, rig.count(CommandCode.STOP))
    }

    @Test
    fun `client death sends nothing, drops its queued commands and its control`() {
        val rig = Rig(core())
        rig.run(500)
        val t = rig.core.requestControl(ui, ClientRole.PROGRAM, "program-binder").token
        assertEquals(ResultCode.OK, rig.core.start(ui, t, 50, 0))
        assertTrue(rig.runUntil(10_000) { rig.link.snapshot(rig.now).startSequence.phase == StartPhase.DONE })
        val before = rig.sent.size
        assertEquals(ResultCode.OK, rig.core.setSpeed(ui, t, 90))
        rig.core.clientDied("program-binder") // між тактами: команда ще в черзі
        rig.run(3_000)
        val after = rig.sent.drop(before).map { it.command }.filter { it != CommandCode.NONE }
        assertEquals(emptyList(), after, "після смерті клієнта — жодної команди")
        assertEquals(Motion.MOVING, rig.motion(), "полотно лишається як було")
        assertEquals(50, rig.treadmill.speedTenthsKmh)
        assertNull(rig.link.snapshot(rig.now).automaticSource)
        assertEquals(ResultCode.INVALID_TOKEN, rig.core.setSpeed(ui, t, 60))
    }

    @Test
    fun `death of one of two clients with the same role keeps the other one's commands`() {
        val rig = Rig(core())
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        val a = rig.core.requestControl(ui, ClientRole.UI, "activity").token
        rig.core.requestControl(ui, ClientRole.UI, "overlay")
        rig.run(1)
        assertEquals(ResultCode.OK, rig.core.setSpeed(ui, a, 70))
        rig.core.clientDied("overlay")
        rig.run(2_000)
        assertEquals(70, rig.treadmill.speedTenthsKmh)
    }

    @Test
    fun `link policy allows a third party only while it holds a token`() {
        val core = Rig(core()).apply { run(500) }.core
        core.requestControl(kino, ClientRole.EXTERNAL, "k")
        core.resolveConsent(consentLog.single().id, allow = true)
        assertFalse(core.canControl(kino.packageName), "дозвіл є, але токена ще немає")
        core.requestControl(kino, ClientRole.EXTERNAL, "k")
        assertTrue(core.canControl(kino.packageName))
        assertFalse(core.canStart(kino.packageName))
        core.clientDied("k")
        assertFalse(core.canControl(kino.packageName))
    }

    @Test
    fun `revoking control takes it away from the active client without STOP`() {
        val rig = Rig(core())
        rig.run(500)
        rig.core.requestControl(kino, ClientRole.EXTERNAL, "k")
        rig.core.resolveConsent(consentLog.single().id, allow = true)
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        rig.core.revoke(kino.packageName, Capability.CONTROL)
        assertEquals(ResultCode.INVALID_TOKEN, rig.core.stop(kino, t))
        rig.run(1_000)
        assertEquals(0, rig.count(CommandCode.STOP))
    }

    @Test
    fun `prepareForUpdate - only our certificate, only at rest, never STOP`() {
        val rig = Rig(core())
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.prepareForUpdate(kino, rig.now, silentPort = true))
        // Кадрів ще не було, порт не «тихий» достатньо довго — не можна.
        assertEquals(ResultCode.NOT_SAFE, rig.core.prepareForUpdate(updater, rig.now, silentPort = false))
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        assertEquals(ResultCode.NOT_SAFE, rig.core.prepareForUpdate(updater, rig.now, silentPort = true), "кадри є, полотно їде")
        rig.treadmill.pressStop()
        assertTrue(rig.runUntil(30_000) { rig.link.snapshot(rig.now).safeForUpdate })
        assertEquals(ResultCode.OK, rig.core.prepareForUpdate(updater, rig.now, silentPort = false))
        val before = rig.sent.size
        rig.run(2_000)
        assertEquals(before, rig.sent.size, "після prepareForUpdate кадри припиняються")
        assertEquals(0, rig.count(CommandCode.STOP))
    }

    @Test
    fun `prepareForUpdate on a silent port without a treadmill is allowed`() {
        val core = core()
        core.attach(TreadmillLink(policy = core))
        assertEquals(ResultCode.OK, core.prepareForUpdate(updater, 10_000_000_000L, silentPort = true))
    }

    /**
     * Інваріант «жодного автоматичного STOP» на рівні сервісу: випадкові клієнти з'являються,
     * керують, вмирають, відкликаються, лінк від'єднується — STOP лише з явного `stop`, а
     * `stop` у цьому тесті не викликається.
     */
    @Test
    fun `no STOP without an explicit stop call, whatever the clients do`() {
        var commands = 0
        repeat(40) { seed ->
            val r = Random(seed)
            val grants = MemoryGrantStore().apply {
                grant(kino.packageName, kino.certSha256, Capability.CONTROL)
                grant(kino.packageName, kino.certSha256, Capability.START)
            }
            val rig = Rig(core(grants))
            val callers = listOf(ui to ClientRole.UI, ui to ClientRole.PROGRAM, kino to ClientRole.EXTERNAL)
            val tokens = HashMap<Int, Pair<Caller, Long>>()
            repeat(50) {
                val i = r.nextInt(callers.size)
                val (caller, role) = callers[i]
                when (r.nextInt(10)) {
                    0 -> tokens[i] = caller to rig.core.requestControl(caller, role, "key$i").token
                    1 -> tokens[i]?.let { rig.core.start(it.first, it.second, r.nextInt(0, 200), r.nextInt(0, 10)) }
                    2 -> tokens[i]?.let { rig.core.setSpeed(it.first, it.second, r.nextInt(0, 200)) }
                    3 -> tokens[i]?.let { rig.core.setIncline(it.first, it.second, r.nextInt(0, 15)) }
                    4 -> rig.core.clientDied("key$i")
                    5 -> tokens[i]?.let { rig.core.releaseControl(it.first, it.second) }
                    6 -> rig.treadmill.pressStop()
                    7 -> rig.treadmill.pressStart()
                    8 -> if (r.nextInt(10) == 0) rig.core.revoke(kino.packageName, Capability.CONTROL)
                    else -> Unit
                }
                rig.run(r.nextLong(50, 1_500))
            }
            if (r.nextBoolean()) rig.core.attach(null)
            rig.run(3_000)
            assertEquals(0, rig.count(CommandCode.STOP), "сценарій $seed")
            commands += rig.sent.count { it.command != CommandCode.NONE }
        }
        assertTrue(commands > 40, "сценарії справді керують: $commands")
    }

    @Test
    fun `consent while the belt moves is queued with a notification and shown only at rest`() {
        val deferred = ArrayList<ConsentRequest>()
        val core = ControlCore(ours, MemoryGrantStore(), clock = { clockMs }, onConsentRequested = { consentLog += it }, onConsentDeferred = { deferred += it })
        val rig = Rig(core)
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(1, deferred.size, "одне сповіщення")
        assertTrue(consentLog.isEmpty(), "діалогу під час бігу немає")
        assertTrue(core.pendingConsents().isEmpty())
        assertTrue(core.releaseDeferredConsents(rig.now).isEmpty(), "ще рухаємось")
        assertEquals(false, core.resolveConsent(deferred[0].id, allow = true), "непоказаний запит не можна підтвердити")
        rig.treadmill.pressStop()
        assertTrue(rig.runUntil(30_000) { rig.motion() == Motion.IDLE })
        assertEquals(listOf(deferred[0].id), core.releaseDeferredConsents(rig.now).map { it.id })
        assertEquals(ResultCode.NEEDS_CONSENT, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertTrue(core.resolveConsent(deferred[0].id, allow = true))
        assertEquals(ResultCode.OK, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(0, rig.count(CommandCode.STOP))
    }

    @Test
    fun `without a link the belt state is unknown - no consent dialog, prepareForUpdate only on a silent port`() {
        val core = core()
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertTrue(consentLog.isEmpty())
        assertEquals(ResultCode.NOT_SAFE, core.prepareForUpdate(updater, 1L, silentPort = false))
        assertEquals(ResultCode.OK, core.prepareForUpdate(updater, 1L, silentPort = true))
    }

    @Test
    fun `tokens per uid are limited, the same client gets its token back`() {
        val core = core()
        repeat(ControlCore.MAX_TOKENS_PER_UID) { assertEquals(ResultCode.OK, core.requestControl(ui, ClientRole.UI, "c$it").code) }
        assertEquals(ResultCode.LIMIT, core.requestControl(ui, ClientRole.UI, "extra").code)
        assertEquals(ResultCode.OK, core.requestControl(ui, ClientRole.UI, "c0").code)
    }

    @Test
    fun `arbiter state is carried to a new link - a paused program stays paused`() {
        val rig = Rig(core())
        rig.run(500)
        val uiT = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        val prog = rig.core.requestControl(updater.copy(uid = 10_003, packageName = "io.github.lakie.treadmill"), ClientRole.PROGRAM, "p")
        val progCaller = updater.copy(uid = 10_003, packageName = "io.github.lakie.treadmill")
        assertEquals(ResultCode.OK, rig.core.start(progCaller, prog.token, 40, 0))
        assertTrue(rig.runUntil(10_000) { rig.link.snapshot(rig.now).startSequence.phase == StartPhase.DONE })
        assertEquals(ResultCode.OK, rig.core.setSpeed(ui, uiT, 50))
        assertEquals(ResultCode.PAUSED, rig.core.setSpeed(progCaller, prog.token, 60))
        val next = rig.core.newLink()
        rig.core.attach(next)
        val carried = next.arbiterState()
        assertEquals(ControlSource.Program, carried.automatic)
        assertTrue(carried.paused, "пауза після ручного втручання переноситься")
        assertTrue(carried.hold, "новий лінк утримує всі автоматичні джерела")
        assertEquals(ResultCode.OK, rig.core.resume(ui, uiT))
        assertEquals(ArbiterState(ControlSource.Program, paused = false, hold = false), next.arbiterState())
    }

    @Test
    fun `granted apps are listed per package and revokeAll takes control away without STOP`() {
        val grants = MemoryGrantStore().apply {
            grant(kino.packageName, kino.certSha256, Capability.CONTROL)
            grant(kino.packageName, kino.certSha256, Capability.START)
        }
        val rig = Rig(core(grants))
        rig.run(500)
        assertEquals(mapOf(kino.packageName to setOf(Capability.CONTROL, Capability.START)), rig.core.grantedPackages())
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertTrue(rig.core.canControl(kino.packageName))
        rig.core.revokeAll(kino.packageName)
        assertEquals(emptyMap(), rig.core.grantedPackages())
        assertFalse(rig.core.canControl(kino.packageName))
        assertEquals(ResultCode.INVALID_TOKEN, rig.core.setSpeed(kino, t, 50))
        rig.run(1_000)
        assertEquals(0, rig.count(CommandCode.STOP))
    }
}
