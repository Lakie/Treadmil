package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.StartPhase
import io.github.lakie.treadmill.link.TreadmillLink
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import org.junit.jupiter.api.Disabled
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 2: спроби зламати `ControlCore` — інваріант «жодного автоматичного STOP і
 * жодної команди руху без дії», дозволи, згода, токени, `prepareForUpdate`, гонки потоків.
 * Тести з `@Disabled("BUG-…")` падають на 7f49a19; опис — у звіті QA етапу 2.
 * BUG-13 знайдено на 7671d0a, виправлено в a29d893 — тест лишається регресійним.
 */
class QaControlCoreTest {
    private val ours = setOf("aa11")
    private val ui = Caller(10_001, "io.github.lakie.treadmill", ours)
    private val updater = Caller(10_002, "io.github.lakie.treadmill.updater", ours)
    private val kino = Caller(10_050, "com.kinomap.app", setOf("bb22"))
    private val evil = Caller(10_066, "com.evil.app", setOf("ee66"))

    private val consentLog = CopyOnWriteArrayList<ConsentRequest>()
    private var clockMs = 0L

    private var store = MemoryGrantStore()

    private fun core(): ControlCore {
        store = MemoryGrantStore()
        return ControlCore(ours, store, clock = { clockMs }, onConsentRequested = { consentLog += it })
    }

    /** Ядро з підключеним лінком, полотно стоїть: діалог згоди показується лише в спокої. */
    private fun idleCore(): ControlCore = Rig(core()).also { it.run(1_000) }.core

    /** Ядро + лінк + віртуальна доріжка у віртуальному часі (крок 1 мс, TX кожні 200 мс). */
    private inner class Rig(val core: ControlCore) {
        var link = TreadmillLink(policy = core)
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
        fun commands() = sent.mapNotNull { it.command }.filter { it != CommandCode.NONE }
        fun snapshot() = link.snapshot(now)
        fun motion() = snapshot().motion

        /** Дозвіл, виданий людиною раніше (потік згоди перевіряють окремі тести). */
        fun grant(pkg: Caller, vararg caps: Capability) {
            caps.forEach { store.grant(pkg.packageName, pkg.certSha256, it) }
        }
    }

    private fun startByKeypad(rig: Rig) {
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
    }

    // ------------------------------------------------------------------ Згода і дозволи

    @Test
    fun `a third party without consent gets no token and cannot move the belt in any way`() {
        val rig = Rig(core())
        rig.run(1_000)
        val r = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k")
        assertEquals(ResultCode.NEEDS_CONSENT, r.code)
        assertEquals(0L, r.token)
        // Вгадані токени (1..50) і роль UI/PROGRAM не допомагають.
        for (t in 0L..50L) {
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.start(kino, t, 50, 0))
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.setSpeed(kino, t, 50))
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.stop(kino, t))
        }
        assertEquals(ResultCode.NEEDS_CONSENT, rig.core.requestControl(kino, ClientRole.UI, "k2").code)
        assertEquals(ResultCode.NEEDS_CONSENT, rig.core.requestControl(kino, ClientRole.PROGRAM, "k3").code)
        rig.run(3_000)
        assertEquals(emptyList(), rig.commands())
        assertEquals(1, consentLog.size, "діалог показано один раз")
    }

    @Test
    fun `a third party asking for the UI role after consent is still EXTERNAL - it cannot resume and its STOP pauses nobody`() {
        val rig = Rig(core())
        rig.grant(kino, Capability.CONTROL)
        val t = rig.core.requestControl(kino, ClientRole.UI, "k").token
        assertTrue(t > 0)
        assertEquals(listOf("com.kinomap.app" to ClientRole.EXTERNAL), rig.core.activeClients().filter { it.first == kino.packageName }.distinct())
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.resume(kino, t))
    }

    @Test
    fun `consent to control does not start anything, consent to start does not start anything either`() {
        val rig = Rig(core())
        rig.run(1_000)
        rig.grant(kino, Capability.CONTROL)
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.NEEDS_CONSENT, rig.core.start(kino, t, 50, 0))
        val id = rig.core.pendingConsents().single { it.capability == Capability.START }.id
        rig.run(2_000)
        assertTrue(rig.core.resolveConsent(id, true))
        rig.run(10_000)
        assertEquals(emptyList(), rig.commands(), "після згоди сервіс сам нічого не робить")
        assertEquals(Motion.IDLE, rig.motion())
        assertEquals(ResultCode.OK, rig.core.start(kino, t, 50, 0))
        assertTrue(rig.runUntil(10_000) { rig.treadmill.speedTenthsKmh == 50 })
    }

    @Test
    fun `a denial gives 10 minutes of silence, then the request may be shown again`() {
        val c = idleCore()
        assertEquals(ResultCode.NEEDS_CONSENT, c.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        c.resolveConsent(c.pendingConsents().single().id, false)
        repeat(100) {
            clockMs += 5_000 // 100 × 5 с < 10 хв
            if (clockMs < ControlCore.DEFAULT_DENY_COOLDOWN_MS) {
                assertEquals(ResultCode.NOT_ALLOWED, c.requestControl(kino, ClientRole.EXTERNAL, "k$it").code)
            }
        }
        assertEquals(1, consentLog.size, "за 10 хв — жодного нового діалогу")
        clockMs = ControlCore.DEFAULT_DENY_COOLDOWN_MS + 1
        assertEquals(ResultCode.NEEDS_CONSENT, c.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(2, consentLog.size)
    }

    @Test
    fun `denial of START does not silence CONTROL and the other way round, and a new cert is a new request`() {
        val c = idleCore()
        c.requestControl(kino, ClientRole.EXTERNAL, "k")
        c.resolveConsent(c.pendingConsents().single().id, true)
        val t = c.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.NEEDS_CONSENT, c.start(kino, t, 30, 0))
        c.resolveConsent(c.pendingConsents().single().id, false)
        assertEquals(ResultCode.NOT_ALLOWED, c.start(kino, t, 30, 0), "START у паузі після відмови")
        assertNotEquals(ResultCode.INVALID_TOKEN, c.setSpeed(kino, t, 30), "токен керування живий")
        val resigned = kino.copy(certSha256 = setOf("dd44"))
        assertEquals(ResultCode.NEEDS_CONSENT, c.requestControl(resigned, ClientRole.EXTERNAL, "r").code, "інший підпис — інший застосунок")
    }

    @Test
    fun `at most 4 pending requests - the fifth app is refused without a dialog`() {
        val c = idleCore()
        val apps = (1..6).map { Caller(20_000 + it, "com.app$it", setOf("c$it")) }
        val codes = apps.map { c.requestControl(it, ClientRole.EXTERNAL, it.packageName).code }
        assertEquals(List(4) { ResultCode.NEEDS_CONSENT } + List(2) { ResultCode.NOT_ALLOWED }, codes)
        assertEquals(4, consentLog.size)
        assertEquals(4, c.pendingConsents().size)
    }

    /**
     * BUG-15 (minor, функціональний): запит згоди без відповіді живе вічно і вдруге не показується.
     * Діалог могли закрити не кнопкою (HOME — це наш же MainActivity; процес діалогу перезапущено;
     * екран вимкнувся), і далі: застосунок назавжди отримує NEEDS_CONSENT без діалогу, а 4 такі
     * «завислі» запити (2 застосунки × керувати/запускати) блокують згоду для всіх інших до
     * перезапуску процесу `:link`. Кроки: requestControl стороннім → діалог → HOME → повторні
     * requestControl через годину: NEEDS_CONSENT, діалогу немає.
     */
    @Disabled("BUG-15: запит згоди без відповіді не має терміну і не показується повторно")
    @Test
    fun `BUG-15 an unanswered consent request is shown again or expires`() {
        val c = idleCore()
        assertEquals(ResultCode.NEEDS_CONSENT, c.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(1, consentLog.size)
        clockMs += 60 * 60 * 1000L // година, діалог загублено
        c.requestControl(kino, ClientRole.EXTERNAL, "k")
        assertTrue(consentLog.size == 2 || c.pendingConsents().isEmpty(), "запит показано знову або він сплив: ${c.pendingConsents()}")
    }

    @Test
    fun `two slow-acting malicious apps cannot spam - each capability is asked once while pending`() {
        val c = idleCore()
        repeat(1000) {
            c.requestControl(evil, ClientRole.EXTERNAL, "e$it")
        }
        assertEquals(1, consentLog.size)
    }

    @Test
    fun `a request during the run is deferred - no dialog, it cannot be resolved blindly, it is shown after the belt stops`() {
        val rig = Rig(core())
        startByKeypad(rig)
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(0, consentLog.size, "під час бігу діалогу немає")
        assertEquals(emptyList(), rig.core.pendingConsents())
        assertEquals(false, rig.core.resolveConsent(1, true), "непоказаний запит не можна схвалити")
        assertEquals(emptyList(), rig.core.releaseDeferredConsents(rig.now), "ще біжимо")
        rig.treadmill.pressStop()
        assertTrue(rig.runUntil(15_000) { rig.motion() == Motion.IDLE })
        val shown = rig.core.releaseDeferredConsents(rig.now)
        assertEquals(1, shown.size)
        assertTrue(rig.core.resolveConsent(shown.single().id, true))
        rig.run(5_000)
        assertEquals(emptyList(), rig.commands(), "згода нічого не запускає")
    }

    @Test
    fun `at most 8 tokens per uid - the ninth binder is refused, an existing binder still gets its token`() {
        val c = core()
        val tokens = (1..8).map { c.requestControl(ui, ClientRole.UI, "b$it") }
        assertTrue(tokens.all { it.code == ResultCode.OK })
        assertEquals(ResultCode.LIMIT, c.requestControl(ui, ClientRole.UI, "b9").code)
        assertEquals(tokens[0].token, c.requestControl(ui, ClientRole.UI, "b1").token)
        c.clientDied("b2")
        assertEquals(ResultCode.OK, c.requestControl(ui, ClientRole.UI, "b9").code)
    }

    // ------------------------------------------------------------------ Токени

    @Test
    fun `a token of another uid or another package name does not work for any method`() {
        val rig = Rig(core())
        startByKeypad(rig)
        val t = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        val thieves = listOf(
            evil,
            ui.copy(uid = 10_099), // той самий пакет, інший uid
            ui.copy(packageName = "io.github.lakie.treadmill.other"), // той самий uid, інший пакет (sharedUserId)
        )
        for (th in thieves) {
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.setSpeed(th, t, 90), "$th")
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.setIncline(th, t, 5), "$th")
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.stop(th, t), "$th")
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.resume(th, t), "$th")
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.releaseControl(th, t), "$th")
            assertEquals(ResultCode.INVALID_TOKEN, rig.core.start(th, t, 30, 0), "$th")
        }
        rig.run(2_000)
        assertEquals(emptyList(), rig.commands())
        assertEquals(ResultCode.OK, rig.core.setSpeed(ui, t, 60), "власник токена не постраждав")
    }

    @Test
    fun `released or dead tokens are not reused - a new client never inherits an old token number`() {
        val c = core()
        val t1 = c.requestControl(ui, ClientRole.UI, "a").token
        c.clientDied("a")
        val t2 = c.requestControl(ui, ClientRole.UI, "b").token
        assertNotEquals(t1, t2)
        assertEquals(ResultCode.INVALID_TOKEN, c.stop(ui, t1))
    }

    // ------------------------------------------------------------------ Інваріант: смерть, відкликання, release

    @Test
    fun `death of an external client during its start sequence - no STOP, no further command, belt keeps what it has`() {
        val rig = Rig(core())
        rig.run(500)
        rig.grant(kino, Capability.CONTROL, Capability.START)
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "kino-binder").token
        assertEquals(ResultCode.OK, rig.core.start(kino, t, 80, 5))
        assertTrue(rig.runUntil(5_000) { rig.snapshot().startSequence.phase == StartPhase.COUNTDOWN })
        val before = rig.sent.size
        rig.core.clientDied("kino-binder")
        rig.run(10_000)
        val after = rig.sent.drop(before).mapNotNull { it.command }.filter { it != CommandCode.NONE }
        assertEquals(emptyList(), after, "після смерті клієнта")
        assertEquals(0, rig.count(CommandCode.STOP))
        assertEquals(Motion.MOVING, rig.motion(), "полотно лишається на стартовій швидкості")
        assertEquals(ResultCode.INVALID_TOKEN, rig.core.setSpeed(kino, t, 90))
    }

    @Test
    fun `revoking START during the countdown sends no STOP`() {
        val rig = Rig(core())
        rig.run(500)
        rig.grant(kino, Capability.CONTROL, Capability.START)
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.OK, rig.core.start(kino, t, 80, 0))
        assertTrue(rig.runUntil(5_000) { rig.snapshot().startSequence.phase == StartPhase.COUNTDOWN })
        rig.core.revoke(kino.packageName, Capability.START)
        rig.run(10_000)
        assertEquals(0, rig.count(CommandCode.STOP))
    }

    @Test
    fun `revoking CONTROL with a queued SET drops it, no STOP, the token is dead`() {
        val rig = Rig(core())
        startByKeypad(rig)
        rig.grant(kino, Capability.CONTROL)
        val t = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        rig.run(1)
        assertEquals(ResultCode.OK, rig.core.setSpeed(kino, t, 90))
        rig.core.revoke(kino.packageName, Capability.CONTROL)
        rig.run(3_000)
        assertEquals(0, rig.count(CommandCode.SET_SPEED))
        assertEquals(0, rig.count(CommandCode.STOP))
        assertEquals(ResultCode.INVALID_TOKEN, rig.core.setSpeed(kino, t, 90))
    }

    @Test
    fun `detaching the link (port reopen, mode switch) with queued commands - the new link starts empty`() {
        val rig = Rig(core())
        startByKeypad(rig)
        val t = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        rig.run(1)
        assertEquals(ResultCode.OK, rig.core.setSpeed(ui, t, 90))
        rig.core.attach(null)
        rig.link.close()
        assertEquals(ResultCode.UNAVAILABLE, rig.core.setSpeed(ui, t, 90))
        rig.link = TreadmillLink(policy = rig.core)
        rig.core.attach(rig.link)
        rig.run(5_000)
        assertEquals(emptyList(), rig.commands(), "новий лінк не успадковує черги")
    }

    // ------------------------------------------------------------------ Ручне втручання

    @Test
    fun `a keypad button pauses the program, only the UI role resumes it`() {
        val rig = Rig(core())
        rig.run(500)
        val p = rig.core.requestControl(updater, ClientRole.PROGRAM, "prog").token
        val u = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, rig.core.start(updater, p, 60, 0))
        assertTrue(rig.runUntil(10_000) { rig.snapshot().startSequence.phase == StartPhase.DONE }, "${rig.snapshot().startSequence}")
        // Не одразу: без подій 6–22 кнопку в перші 200 мс перекриває другий кадр SET_SPEED (див. звіт).
        rig.run(1_000)
        rig.treadmill.pressSpeedUp()
        rig.run(1_000)
        assertTrue(rig.snapshot().automaticPaused, "${rig.snapshot()}")
        assertEquals(ResultCode.PAUSED, rig.core.setSpeed(updater, p, 80))
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.resume(updater, p), "програма сама себе не відновлює")
        rig.grant(kino, Capability.CONTROL)
        val k = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.resume(kino, k))
        assertTrue(rig.snapshot().automaticPaused)
        assertEquals(ResultCode.OK, rig.core.resume(ui, u))
        assertEquals(ResultCode.OK, rig.core.setSpeed(updater, p, 80))
    }

    @Test
    fun `with keypad button events a press right after the program's SET pauses the program`() {
        val core = core()
        val evRig = object {
            val link = TreadmillLink(policy = core)
            val treadmill = VirtualTreadmill(config = VirtualTreadmill.Config(buttonEvents = true))
        }
        core.attach(evRig.link)
        val sent = ArrayList<CommandFrame>()
        var ms = 0L
        var nextTx = 0L
        fun run(d: Long) {
            val end = ms + d
            while (ms < end) {
                ms++
                val now = ms * 1_000_000L
                evRig.treadmill.drain(now) { evRig.link.onBytes(byteArrayOf(it.value), 0, 1, it.atNanos) }
                if (ms >= nextTx) {
                    nextTx += 200
                    val bytes = evRig.link.nextTxFrame(now) ?: continue
                    sent += requireNotNull(CommandFrame.decode(bytes))
                    evRig.treadmill.receive(bytes)
                }
            }
        }
        run(500)
        val p = core.requestControl(updater, ClientRole.PROGRAM, "prog").token
        assertEquals(ResultCode.OK, core.start(updater, p, 60, 0))
        while (evRig.link.snapshot(ms * 1_000_000L).startSequence.phase != StartPhase.DONE && ms < 15_000) run(1)
        evRig.treadmill.pressSpeedUp()
        run(1_500)
        // Обмеження, не баг: другий кадр SET_SPEED (60) уже в дорозі й перекриває натискання (61) —
        // лінк про кнопку ще не знає. Але подію 6–22 він бачить: програма на паузі, далі не шле.
        assertTrue(evRig.link.snapshot(ms * 1_000_000L).automaticPaused)
        val after = sent.size
        run(3_000)
        assertEquals(emptyList(), sent.drop(after).mapNotNull { it.command }.filter { it != CommandCode.NONE })
    }

    // ------------------------------------------------------------------ prepareForUpdate

    @Test
    fun `prepareForUpdate - third party refused even with consent, moving belt refused, repeated and racing calls send nothing`() {
        val rig = Rig(core())
        rig.grant(kino, Capability.CONTROL, Capability.START)
        startByKeypad(rig)
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.prepareForUpdate(kino, rig.now, silentPort = true))
        assertEquals(ResultCode.NOT_SAFE, rig.core.prepareForUpdate(updater, rig.now, silentPort = true), "кадри є — тиша порту не рахується")
        val u = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, rig.core.stop(ui, u))
        assertTrue(rig.runUntil(15_000) { rig.motion() == Motion.IDLE })
        rig.run(4_000)
        assertEquals(ResultCode.OK, rig.core.prepareForUpdate(updater, rig.now, silentPort = false))
        assertEquals(ResultCode.CLOSED, rig.core.start(ui, u, 30, 0))
        assertEquals(ResultCode.CLOSED, rig.core.setSpeed(ui, u, 30))
        val stops = rig.count(CommandCode.STOP)
        rig.core.prepareForUpdate(updater, rig.now, silentPort = false)
        rig.run(3_000)
        assertEquals(stops, rig.count(CommandCode.STOP))
        assertEquals(CommandCode.STOP, rig.commands().last(), "після prepareForUpdate — жодної команди")
    }

    /**
     * BUG-13 (major, виправлено в a29d893): `prepareForUpdate` без підключеного лінку повертав OK без жодної перевірки.
     * Лінк відключений у вікні watchdog (2 с після помилки порту), під час перемикання транспорту
     * і постійно, якщо порт не відкривається (EACCES/EBUSY). Агент вважає OK остаточним дозволом
     * (Р7.6) і встановлює :app, а стан полотна в цей момент невідомий. Гейт агента перед тим міг
     * сказати SAFE_IDLE за секунди до того. Кроки: сервіс на справжньому порту → обрив читання
     * (watchdog закрив лінк) → у ці 2 с агент кличе prepareForUpdate → OK.
     */
    @Test
    fun `BUG-13 prepareForUpdate without an attached link is not OK, unless the port is silent`() {
        val c = core()
        c.attach(null)
        assertNotEquals(ResultCode.OK, c.prepareForUpdate(updater, 0L, silentPort = false))
        assertEquals(ResultCode.NOT_ALLOWED, c.prepareForUpdate(kino, 0L, silentPort = true))
    }

    @Test
    fun `prepareForUpdate racing with start from another thread - either start wins and prepare is refused, or start gets CLOSED`() {
        repeat(30) { round ->
            val rig = Rig(core())
            rig.run(5_000) // спокій ≥ 3 с
            val u = rig.core.requestControl(ui, ClientRole.UI, "ui").token
            val go = CountDownLatch(1)
            var startCode = -1
            val th = Thread {
                go.await()
                startCode = rig.core.start(ui, u, 40, 0)
            }
            th.start()
            go.countDown()
            val prep = rig.core.prepareForUpdate(updater, rig.now, silentPort = false)
            th.join()
            val ok = (prep == ResultCode.OK && startCode == ResultCode.CLOSED) ||
                (prep == ResultCode.NOT_SAFE && startCode == ResultCode.OK)
            assertTrue(ok, "раунд $round: prepare=$prep start=$startCode")
            rig.run(2_000)
            if (prep == ResultCode.OK) assertEquals(emptyList(), rig.commands())
        }
    }

    // ------------------------------------------------------------------ Випадкові сценарії і гонки

    @Test
    fun `random clients, deaths, revocations, releases, detaches and prepareForUpdate - no STOP without stop(), no command without a call`() {
        val rnd = Random(2026)
        repeat(30) { scenario ->
            val rig = Rig(core())
            rig.grant(kino, Capability.CONTROL, Capability.START)
            rig.run(500)
            if (rnd.nextBoolean()) rig.treadmill.pressStart()
            val clients = listOf(ui to ClientRole.UI, updater to ClientRole.PROGRAM, kino to ClientRole.EXTERNAL)
            val tokens = HashMap<Int, Long>()
            var accepted = 0
            repeat(150) {
                val (who, role) = clients[rnd.nextInt(clients.size)]
                val key = "${who.uid}-${rnd.nextInt(2)}"
                when (rnd.nextInt(9)) {
                    0 -> tokens[who.uid] = rig.core.requestControl(who, role, key).token
                    1 -> if (rig.core.start(who, tokens[who.uid] ?: 0, rnd.nextInt(3, 160), rnd.nextInt(0, 12)) == ResultCode.OK) accepted++
                    2 -> if (rig.core.setSpeed(who, tokens[who.uid] ?: 0, rnd.nextInt(3, 160)) == ResultCode.OK) accepted++
                    3 -> if (rig.core.setIncline(who, tokens[who.uid] ?: 0, rnd.nextInt(0, 12)) == ResultCode.OK) accepted++
                    4 -> rig.core.clientDied(key)
                    5 -> rig.core.revoke(kino.packageName, if (rnd.nextBoolean()) Capability.CONTROL else Capability.START)
                    6 -> rig.core.releaseControl(who, tokens[who.uid] ?: 0)
                    7 -> rig.treadmill.apply { if (rnd.nextBoolean()) pressSpeedUp() else pressInclineUp() }
                    8 -> rig.core.resume(who, tokens[who.uid] ?: 0)
                }
                rig.run(rnd.nextLong(1, 400))
            }
            rig.run(10_000)
            assertEquals(0, rig.count(CommandCode.STOP), "сценарій $scenario")
            assertTrue(rig.commands().size <= accepted * 6, "сценарій $scenario: команд ${rig.commands().size}, прийнятих викликів $accepted")
        }
    }

    @Test
    fun `concurrent binder threads hammering the core while the link thread runs - no exception, no deadlock, no STOP`() {
        val c = core()
        c.requestControl(kino, ClientRole.EXTERNAL, "probe")
        c.pendingConsents().forEach { c.resolveConsent(it.id, true) }
        val link = TreadmillLink(policy = c)
        c.attach(link)
        val treadmill = VirtualTreadmill()
        val stops = AtomicInteger()
        val errors = CopyOnWriteArrayList<Throwable>()
        val stopFlag = AtomicBoolean(false)
        val nowNs = java.util.concurrent.atomic.AtomicLong(0)
        val io = Thread {
            var ms = 0L
            var nextTx = 0L
            try {
                while (ms < 60_000) {
                    ms++
                    val now = ms * 1_000_000L
                    nowNs.set(now)
                    synchronized(treadmill) { treadmill.drain(now) { link.onBytes(byteArrayOf(it.value), 0, 1, it.atNanos) } }
                    if (ms >= nextTx) {
                        nextTx += 200
                        val bytes = link.nextTxFrame(now) ?: break
                        if (CommandFrame.decode(bytes)?.command == CommandCode.STOP) stops.incrementAndGet()
                        synchronized(treadmill) { treadmill.receive(bytes) }
                    }
                }
            } catch (e: Throwable) {
                errors += e
            } finally {
                stopFlag.set(true)
            }
        }
        val callers = listOf(ui to ClientRole.UI, updater to ClientRole.PROGRAM, kino to ClientRole.EXTERNAL)
        val workers = (0 until 6).map { w ->
            Thread {
                val rnd = Random(w)
                try {
                    while (!stopFlag.get()) {
                        val (who, role) = callers[rnd.nextInt(callers.size)]
                        val key = "k$w-${rnd.nextInt(3)}"
                        val t = c.requestControl(who, role, key).token
                        when (rnd.nextInt(8)) {
                            0 -> c.start(who, t, rnd.nextInt(3, 120), 0)
                            1 -> c.setSpeed(who, t, rnd.nextInt(3, 120))
                            2 -> c.setIncline(who, t, rnd.nextInt(0, 10))
                            3 -> c.clientDied(key)
                            4 -> c.revoke(kino.packageName, Capability.START)
                            5 -> c.releaseControl(who, t)
                            6 -> c.snapshot(nowNs.get())
                            7 -> { c.pendingConsents().forEach { c.resolveConsent(it.id, rnd.nextBoolean()) }; c.requestControl(kino, ClientRole.EXTERNAL, key); c.start(kino, t, 40, 0) }
                        }
                        if (rnd.nextInt(50) == 0) synchronized(treadmill) { treadmill.pressStart() }
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        io.start()
        workers.forEach { it.start() }
        io.join(120_000)
        workers.forEach { it.join(10_000) }
        assertTrue(!io.isAlive && workers.none { it.isAlive }, "дедлок")
        assertEquals(emptyList(), errors.map { it.toString() })
        assertEquals(0, stops.get())
    }
}
