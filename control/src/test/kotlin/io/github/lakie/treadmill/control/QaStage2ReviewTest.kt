package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.TreadmillLink
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Protocol
import org.junit.jupiter.api.Disabled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 2 після рев'ю (a29d893): утримання автоматичних джерел на новому лінку,
 * згода лише в спокої, обхід «LATER». Тести з `@Disabled("BUG-…")` падають на b48b47a.
 */
class QaStage2ReviewTest {
    private val ms = 1_000_000L
    private val ours = setOf("aa11")
    private val ui = Caller(10_001, "io.github.lakie.treadmill", ours)
    private val updater = Caller(10_002, "io.github.lakie.treadmill.updater", ours)
    private val kino = Caller(10_050, "com.kinomap.app", setOf("bb22"))

    private var clockMs = 0L
    private val store = MemoryGrantStore()
    private val shown = ArrayList<ConsentRequest>()
    private val deferred = ArrayList<ConsentRequest>()

    private fun core() = ControlCore(ours, store, clock = { clockMs }, onConsentRequested = { shown += it }, onConsentDeferred = { deferred += it })

    private fun frame(speed: Int, second: Int, event: Int = 0): ByteArray = ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
        it[0] = Protocol.HEADER.toByte()
        it[3] = speed.toByte()
        it[5] = event.toByte()
        it[11] = (second / 60).toByte()
        it[12] = (second % 60).toByte()
        it[15] = Protocol.xor(it, 0, 15).toByte()
    }

    /** Лінк, який годуємо кадрами вручну (кожні 120 мс). */
    private class Feeder(val link: TreadmillLink) {
        var t = 0L
        var sec = 10
        fun feed(f: (Int) -> ByteArray, n: Int = 1) = repeat(n) {
            t += 120_000_000L
            if (t % 1_000_000_000L < 120_000_000L) sec++
            val b = f(sec)
            link.onBytes(b, 0, b.size, t)
        }
        fun tx(): CommandCode? = CommandFrame.decode(requireNotNull(link.nextTxFrame(t)))?.command
    }

    /** Ядро + лінк + віртуальна доріжка (крок 1 мс, TX кожні 200 мс). */
    private class Rig(val core: ControlCore, var link: TreadmillLink = core.newLink()) {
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

        fun commands() = sent.mapNotNull { it.command }.filter { it != CommandCode.NONE }
        fun snapshot() = link.snapshot(now)
        fun motion() = snapshot().motion

        /** Перевідкриття порту: старий лінк закрито, новий — з перенесеним станом арбітра. */
        fun reopen() {
            val old = link
            core.attach(null)
            old.close()
            link = core.newLink()
            core.attach(link)
        }
    }

    // ------------------------------------------------------------------ Утримання на новому лінку

    @Test
    fun `after a reopen during the run the program is held - no command until a human resume, the program cannot resume itself`() {
        val rig = Rig(core())
        rig.run(1_000) // спокій знімає утримання першого лінку сервісу
        val p = rig.core.requestControl(updater, ClientRole.PROGRAM, "prog").token
        val u = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, rig.core.start(updater, p, 60, 0))
        assertTrue(rig.runUntil(10_000) { rig.treadmill.speedTenthsKmh == 60 })
        rig.reopen()
        rig.run(1_000)
        assertEquals(Motion.MOVING, rig.motion())
        assertTrue(rig.snapshot().automaticHold)
        val before = rig.sent.size
        assertEquals(ResultCode.PAUSED, rig.core.setSpeed(updater, p, 80))
        assertEquals(ResultCode.NOT_ALLOWED, rig.core.resume(updater, p))
        rig.reopen() // ще одне перевідкриття не знімає утримання
        rig.run(1_000)
        assertEquals(ResultCode.PAUSED, rig.core.setSpeed(updater, p, 80))
        assertEquals(emptyList(), rig.sent.drop(before).mapNotNull { it.command }.filter { it != CommandCode.NONE })
        assertEquals(ResultCode.OK, rig.core.resume(ui, u))
        assertEquals(ResultCode.OK, rig.core.setSpeed(updater, p, 80))
    }

    @Test
    fun `a human STOP and a screen speed change still work during the hold`() {
        val rig = Rig(core())
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        rig.run(3_000) // таймер пішов: новий лінк не сплутає 0.3 км/год з відліком
        rig.reopen()
        rig.run(500)
        assertTrue(rig.snapshot().automaticHold)
        val u = rig.core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, rig.core.setSpeed(ui, u, 50), "людина з екрана — не автоматичне джерело")
        rig.run(1_000)
        assertEquals(ResultCode.OK, rig.core.stop(ui, u))
        assertTrue(rig.runUntil(15_000) { rig.motion() == Motion.IDLE })
    }

    @Test
    fun `a new service process while the belt runs holds an external app that never controlled before`() {
        store.grant(kino.packageName, kino.certSha256, Capability.CONTROL)
        store.grant(kino.packageName, kino.certSha256, Capability.START)
        val rig = Rig(core()) // ControlCore новий — ArbiterState.RESTART
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        val k = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.PAUSED, rig.core.setSpeed(kino, k, 90))
        rig.run(2_000)
        assertEquals(emptyList(), rig.commands())
    }

    /**
     * BUG-16 (minor, залежить від хибних кадрів): утримання знімається **одним** кадром зі
     * швидкістю 0 ([io.github.lakie.treadmill.link.Arbiter.onIdleSeen]). Фільтр аномалій A-X-A
     * стосується лише змін швидкості під час руху, а перехід у IDLE відбувається з одного кадру.
     * Хибний кадр зі швидкістю 0 посеред бігу після перевідкриття — і програма знову керує
     * полотном, стан якого сервіс не встановив. Той самий кадр відкриває відкладені запити згоди
     * (`releaseDeferredConsents`) посеред бігу.
     */
    @Disabled("BUG-16: утримання і відкладена згода знімаються одним кадром зі швидкістю 0")
    @Test
    fun `BUG-16 a single zero-speed frame in the middle of the run does not lift the hold nor release deferred consents`() {
        store.grant(kino.packageName, kino.certSha256, Capability.CONTROL)
        val c = core()
        val link = c.newLink()
        c.attach(link)
        val f = Feeder(link)
        f.feed({ s -> frame(50, s) }, 20)
        val p = c.requestControl(updater, ClientRole.PROGRAM, "prog").token
        assertEquals(ResultCode.PAUSED, c.setSpeed(updater, p, 60))
        val evil = Caller(10_070, "com.other.app", setOf("dd"))
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, c.requestControl(evil, ClientRole.EXTERNAL, "e").code)
        f.feed({ s -> frame(0, s) }) // одиночний хибний кадр
        val released = c.releaseDeferredConsents(f.t)
        f.feed({ s -> frame(50, s) }, 5)
        assertTrue(link.snapshot(f.t).automaticHold, "утримання лишилось")
        assertEquals(ResultCode.PAUSED, c.setSpeed(updater, p, 60))
        assertEquals(emptyList(), released, "діалог згоди посеред бігу")
    }

    @Test
    fun `a real stop of the belt lifts the hold`() {
        val c = core()
        val link = c.newLink()
        c.attach(link)
        val f = Feeder(link)
        f.feed({ s -> frame(50, s) }, 10)
        f.feed({ s -> frame(40, s, 0x63) }, 5)
        f.feed({ s -> frame(0, s, 0x02) })
        f.feed({ s -> frame(0, s) }, 10)
        assertEquals(false, link.snapshot(f.t).automaticHold)
    }

    // ------------------------------------------------------------------ Згода лише в спокої

    /**
     * BUG-17 (minor): діалог згоди показано в спокої, людина стала на доріжку й запустила полотно
     * кнопкою — запит лишається «показаним» і його можна схвалити посеред бігу; ConsentActivity
     * при цьому лишається на екрані поверх тренування. Очікування: з рухом запит знову відкладається
     * (зникає з `pendingConsents`, `resolveConsent` повертає false), діалог показується після зупинки.
     */
    @Disabled("BUG-17: показаний запит згоди лишається відкритим і схвалюється, коли полотно рушило з клавіатури")
    @Test
    fun `BUG-17 a consent shown at rest is withdrawn when the belt starts from the keypad`() {
        val rig = Rig(core())
        rig.run(1_000)
        assertEquals(ResultCode.NEEDS_CONSENT, rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        val id = shown.single().id
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        assertEquals(emptyList(), rig.core.pendingConsents(), "під час бігу діалогу немає")
        assertEquals(false, rig.core.resolveConsent(id, true))
    }

    @Test
    fun `LATER cannot be bypassed - retries, the START capability, the UI role and a second binder all stay deferred during the run`() {
        store.grant(kino.packageName, kino.certSha256, Capability.CONTROL)
        val rig = Rig(core())
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { rig.motion() == Motion.MOVING })
        val other = Caller(10_071, "com.other.app", setOf("ff"))
        repeat(50) {
            assertEquals(ResultCode.NEEDS_CONSENT_LATER, rig.core.requestControl(other, ClientRole.entries[it % 3], "o$it").code)
            rig.run(20)
        }
        val k = rig.core.requestControl(kino, ClientRole.EXTERNAL, "k").token
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, rig.core.start(kino, k, 50, 0))
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, rig.core.start(kino, k, 50, 0))
        assertEquals(emptyList(), shown, "жодного діалогу під час бігу")
        assertEquals(2, deferred.size, "по одному сповіщенню на запит")
        assertTrue(rig.core.pendingConsents().isEmpty())
        rig.core.pendingConsents().forEach { rig.core.resolveConsent(it.id, true) }
        for (id in 1L..10L) assertEquals(false, rig.core.resolveConsent(id, true), "сліпе схвалення id=$id")
    }

    @Test
    fun `while the link is detached (port reopen) a request is deferred, not shown`() {
        val c = core()
        c.attach(null)
        assertEquals(ResultCode.NEEDS_CONSENT_LATER, c.requestControl(kino, ClientRole.EXTERNAL, "k").code)
        assertEquals(emptyList(), c.releaseDeferredConsents(0))
        assertEquals(emptyList(), shown)
    }
}
