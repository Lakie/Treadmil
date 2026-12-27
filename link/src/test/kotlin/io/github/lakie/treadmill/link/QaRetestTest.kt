package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Protocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), регресійний ретест після доопрацювання етапу 1 (15103c1…c3e9bf8).
 *
 * «Злі» сценарії для нових механізмів: START/STOP з повтором лише без луни, фільтр аномалій
 * (A, X, A), коалесценція черги на release/LOST, атрибуція власного STOP.
 *
 * Тести з `@Disabled("BUG-…")` падають на c3e9bf8; опис і кроки — у звіті ретесту.
 * Після виправлення прибрати `@Disabled`.
 *
 * [Rig] — як [Sim], але приймання (keypad → планшет) і передачу (планшет → keypad) можна
 * обривати окремо: так моделюються втрата кадрів луни і команда, якої клавіатура не почула.
 */
class QaRetestTest {
    private val ms = 1_000_000L

    private class Rig(
        val link: TreadmillLink = TreadmillLink(),
        val treadmill: VirtualTreadmill = VirtualTreadmill(),
    ) {
        var nowMs = 0L
            private set
        var rxBlocked = false
        var txBlocked = false
        val sent = ArrayList<Pair<Long, CommandFrame>>()
        var onTx: (CommandFrame) -> Unit = {}
        private var nextTxMs = 0L
        val now: Long get() = nowMs * 1_000_000L

        fun snapshot(): LinkSnapshot = link.snapshot(now)

        fun run(durationMs: Long) {
            val end = nowMs + durationMs
            while (nowMs < end) step()
        }

        fun runUntil(maxMs: Long, condition: (LinkSnapshot) -> Boolean): Boolean {
            val end = nowMs + maxMs
            while (nowMs < end) {
                step()
                if (condition(snapshot())) return true
            }
            return false
        }

        fun count(code: CommandCode): Int = sent.count { it.second.command == code }

        private fun step() {
            nowMs++
            treadmill.drain(now) { b -> if (!rxBlocked) link.onBytes(byteArrayOf(b.value), 0, 1, b.atNanos) }
            if (nowMs >= nextTxMs) {
                nextTxMs += 200
                val bytes = link.nextTxFrame(now) ?: return
                val frame = requireNotNull(CommandFrame.decode(bytes))
                sent += nowMs to frame
                if (!txBlocked) treadmill.receive(bytes)
                onTx(frame)
            }
        }
    }

    private val allowAll = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }

    private fun status(speed: Int, second: Int, event: Int = 0, incline: Int = 0): ByteArray =
        ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
            it[0] = Protocol.HEADER.toByte()
            it[3] = speed.toByte()
            it[4] = incline.toByte()
            it[5] = event.toByte()
            it[11] = (second / 60).toByte()
            it[12] = (second % 60).toByte()
            it[15] = Protocol.xor(it, 0, 15).toByte()
        }

    private fun TreadmillLink.feed(frame: ByteArray, atNanos: Long) = onBytes(frame, 0, frame.size, atNanos)

    private fun TreadmillLink.tx(atNanos: Long): CommandCode? = CommandFrame.decode(requireNotNull(nextTxFrame(atNanos)))?.command

    // ------------------------------------------------------------------------------------------
    // BUG-11: повтор START спрацьовує на ТИШУ (жодного кадру після START), а не на «кадри є, луни
    // немає». Саме в тиші могла загубитися фізична кнопка Стоп — повторний START запускає полотно
    // після того, як людина його зупинила.
    // ------------------------------------------------------------------------------------------

    @Test
    fun `BUG-11a START is not repeated when no status frame at all arrived after it`() {
        val link = TreadmillLink()
        var t = 0L
        repeat(10) {
            t += 120 * ms
            link.feed(status(0, 0), t)
        }
        assertEquals(CommandResult.ACCEPTED, link.start(ControlSource.LocalUi, 50))
        assertEquals(CommandCode.START, link.tx(t + 1 * ms))
        assertEquals(CommandCode.NONE, link.tx(t + 201 * ms))
        // 400 мс — жодного кадру (шум на лінії, потік читання стоїть). Зв'язок ще CONNECTED (< 500 мс).
        val retry = link.tx(t + 401 * ms)
        assertEquals(CommandCode.NONE, retry, "«немає луни» без жодного кадру — це «немає інформації», а не «не почула»")
    }

    @Test
    fun `BUG-11b physical Stop during the countdown with lost echo frames - the belt is not started again`() {
        val restarted = ArrayList<Int>()
        // Фаза TX відносно кадрів клавіатури повторюється кожні lcm(200, 120) = 600 мс.
        for (offset in 0 until 600 step 10) {
            val rig = Rig()
            rig.run(1_000L + offset)
            var startTxAt = -1L
            rig.onTx = { f ->
                if (f.command == CommandCode.START && startTxAt < 0) {
                    startTxAt = rig.nowMs
                    rig.rxBlocked = true // луна 01 і 02 не доходять до планшета
                }
            }
            assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.LocalUi, 50))
            assertTrue(rig.runUntil(400) { startTxAt >= 0 })
            rig.run(100)
            assertEquals(VirtualTreadmill.Phase.COUNTDOWN, rig.treadmill.phase)
            rig.treadmill.pressStop() // людина: «ні, не стартуємо»
            assertEquals(VirtualTreadmill.Phase.IDLE, rig.treadmill.phase)
            rig.run(400)
            rig.rxBlocked = false
            rig.run(4_000)
            if (rig.treadmill.phase != VirtualTreadmill.Phase.IDLE) restarted += offset
        }
        assertEquals(emptyList(), restarted, "зсуви, на яких полотно стартувало після фізичного Стопу")
    }

    @Test
    fun `START is repeated once when frames keep coming but the keypad did not hear the first START`() {
        val rig = Rig()
        rig.run(1_000)
        rig.txBlocked = true // перший START клавіатура не чує, далі — чує
        rig.onTx = { f -> if (f.command == CommandCode.START) rig.txBlocked = false }
        assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.LocalUi, 50))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE }, "${rig.snapshot().startSequence}")
        assertEquals(2, rig.count(CommandCode.START))
        val starts = rig.sent.filter { it.second.command == CommandCode.START }.map { it.first }
        assertTrue(starts[1] - starts[0] >= 400, "повтор не раніше ніж через echoWaitMs: $starts")
        assertEquals(50, rig.treadmill.speedTenthsKmh)
    }

    @Test
    fun `an echoed START is never repeated, whatever the TX phase relative to the keypad frames`() {
        for (offset in 0 until 600 step 10) {
            val rig = Rig()
            rig.run(1_000L + offset)
            assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.LocalUi, 50))
            assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE }, "offset $offset")
            assertEquals(1, rig.count(CommandCode.START), "offset $offset")
        }
    }

    @Test
    fun `STOP pressed while START waits for its echo replaces the START retry`() {
        val rig = Rig()
        rig.run(1_000)
        rig.onTx = { f -> if (f.command == CommandCode.START) rig.rxBlocked = true }
        assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.LocalUi, 50))
        assertTrue(rig.runUntil(400) { rig.count(CommandCode.START) == 1 })
        assertEquals(CommandResult.ACCEPTED, rig.link.stop(ControlSource.LocalUi))
        rig.rxBlocked = false
        rig.run(5_000)
        assertEquals(1, rig.count(CommandCode.START), "після STOP повтору START немає")
        assertTrue(rig.count(CommandCode.STOP) >= 1)
        assertEquals(VirtualTreadmill.Phase.IDLE, rig.treadmill.phase)
        assertEquals(0, rig.count(CommandCode.SET_SPEED))
    }

    // ------------------------------------------------------------------------------------------
    // BUG-12: атрибуція «наш STOP» живе до 60 с, якщо клавіатура STOP не почула. Тоді фізичний
    // Стоп людини приписується нам: автоматичне джерело не ставиться на паузу і може знову
    // стартувати полотно, яке людина щойно зупинила.
    // ------------------------------------------------------------------------------------------

    @Test
    fun `BUG-12 physical Stop after an unheard screen STOP pauses the program`() {
        val rig = Rig()
        rig.run(500)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.Program, 50))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        rig.txBlocked = true // клавіатура не чує: STOP і його повтор губляться
        assertEquals(CommandResult.ACCEPTED, rig.link.stop(ControlSource.LocalUi))
        rig.run(2_000)
        rig.txBlocked = false
        assertEquals(VirtualTreadmill.Phase.RUNNING, rig.treadmill.phase, "STOP не дійшов, полотно їде")
        rig.run(3_000)
        rig.treadmill.pressStop() // людина зупиняє кнопкою клавіатури
        assertTrue(rig.runUntil(15_000) { it.motion == Motion.IDLE })
        assertTrue(rig.snapshot().automaticPaused, "фізичний Стоп — ручне втручання (Р3a)")
        assertEquals(CommandResult.REJECTED_PAUSED, rig.link.start(ControlSource.Program, 50), "програма не може знову стартувати")
    }

    @Test
    fun `own echoed STOP of an external app does not pause it, a later physical Stop does`() {
        val app = ControlSource.External("com.example.app")
        val rig = Rig(TreadmillLink(policy = allowAll))
        rig.run(500)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(app, 80))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        assertEquals(CommandResult.ACCEPTED, rig.link.stop(app))
        assertTrue(rig.runUntil(20_000) { it.motion == Motion.IDLE })
        assertEquals(false, rig.snapshot().automaticPaused, "власний STOP застосунку")
        rig.run(1_000)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(app, 80))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        rig.treadmill.pressStop()
        assertTrue(rig.runUntil(20_000) { it.motion == Motion.IDLE })
        assertTrue(rig.snapshot().automaticPaused, "фізичний Стоп після нашого відлунаного STOP")
    }

    // ------------------------------------------------------------------------------------------
    // Фільтр аномалій і STOP людини
    // ------------------------------------------------------------------------------------------

    @Test
    fun `a suspected anomalous frame does not delay a human STOP`() {
        val link = TreadmillLink()
        var t = 0L
        var sec = 1
        fun feed(speed: Int) {
            t += 120 * ms
            if (t % (1_000 * ms) < 120 * ms) sec++
            link.feed(status(speed, sec), t)
        }
        repeat(10) { feed(50) }
        feed(90) // одиночний хибний кадр — підозра, команди руху стоять
        assertEquals(CommandResult.ACCEPTED, link.stop(ControlSource.LocalUi))
        assertEquals(CommandCode.STOP, link.tx(t + 1 * ms), "STOP людини йде попри підозру")
        feed(90) // підозра підтверджується як ручна зміна — STOP вже пішов
        assertEquals(CommandCode.NONE, link.tx(t + 201 * ms))
    }

    @Test
    fun `motion commands are held while an anomaly is suspected and the inflight SET resumes after A, X, A`() {
        val link = TreadmillLink()
        var t = 0L
        fun feed(speed: Int) {
            t += 120 * ms
            link.feed(status(speed, (t / 1_000_000_000L).toInt() + 1), t)
        }
        repeat(10) { feed(50) }
        assertEquals(CommandResult.ACCEPTED, link.setSpeed(ControlSource.LocalUi, 70))
        assertEquals(CommandCode.SET_SPEED, link.tx(t))
        feed(33)
        assertEquals(CommandCode.NONE, link.tx(t), "під час підозри другий кадр SET_SPEED притримано")
        feed(50)
        assertEquals(CommandCode.SET_SPEED, link.tx(t), "після A, X, A — другий кадр SET_SPEED")
        assertEquals(CommandCode.NONE, link.tx(t))
    }

    // ------------------------------------------------------------------------------------------
    // Коалесценція черги на release / LOST
    // ------------------------------------------------------------------------------------------

    @Test
    fun `release in the middle of a two-frame SET_SPEED drops the second frame`() {
        val rig = Rig()
        rig.run(500)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.Program, 50))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        rig.onTx = { f -> if (f.command == CommandCode.SET_SPEED && f.speedTenthsKmh == 70) rig.link.release(ControlSource.Program) }
        assertEquals(CommandResult.ACCEPTED, rig.link.setSpeed(ControlSource.Program, 70))
        rig.run(2_000)
        assertEquals(1, rig.sent.count { it.second.command == CommandCode.SET_SPEED && it.second.speedTenthsKmh == 70 })
    }

    @Test
    fun `release of the program keeps the screen command queued at the same time`() {
        val rig = Rig()
        rig.run(500)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.Program, 50))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        rig.onTx = {}
        rig.run(1) // між тактами
        assertEquals(CommandResult.ACCEPTED, rig.link.setIncline(ControlSource.LocalUi, 4))
        rig.link.release(ControlSource.Program)
        rig.run(2_000)
        assertEquals(4, rig.treadmill.inclinePercent, "команда людини не викинута разом з програмою")
    }

    @Test
    fun `commands queued before LOST are never transmitted after the link comes back`() {
        val rig = Rig(TreadmillLink(policy = allowAll))
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { it.motion == Motion.MOVING })
        rig.rxBlocked = true
        assertEquals(CommandResult.ACCEPTED, rig.link.setSpeed(ControlSource.LocalUi, 90))
        assertEquals(CommandResult.ACCEPTED, rig.link.setIncline(ControlSource.LocalUi, 5))
        val cutAt = rig.nowMs
        rig.run(4_000)
        assertEquals(Connection.LOST, rig.snapshot().connection)
        rig.rxBlocked = false
        assertTrue(rig.runUntil(2_000) { it.connection == Connection.CONNECTED && it.motion == Motion.MOVING })
        rig.run(3_000)
        val late = rig.sent.filter { it.first > cutAt + 500 && it.second.command != CommandCode.NONE }
        assertEquals(emptyList(), late.map { it.second.command }, "команди після STALE/LOST")
    }

    @Test
    fun `slider burst is coalesced - only the last value reaches the keypad, at most two frames`() {
        val rig = Rig()
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { it.motion == Motion.MOVING })
        rig.run(1)
        for (v in 40..90) assertEquals(CommandResult.ACCEPTED, rig.link.setSpeed(ControlSource.LocalUi, v))
        rig.run(2_000)
        val speeds = rig.sent.filter { it.second.command == CommandCode.SET_SPEED }.map { it.second.speedTenthsKmh }
        assertEquals(listOf(90, 90), speeds)
        assertEquals(90, rig.treadmill.speedTenthsKmh)
    }
    // ------------------------------------------------------------------------------------------
    // Добиття мутантів, що вижили (N20, N21, N23)
    // ------------------------------------------------------------------------------------------

    @Test
    fun `a screen command queued together with STOP is dropped - nothing hangs in the queue and the gate opens`() {
        val rig = Rig()
        rig.run(500)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(6_000) { it.motion == Motion.MOVING })
        rig.run(1)
        assertEquals(CommandResult.ACCEPTED, rig.link.setSpeed(ControlSource.LocalUi, 90))
        assertEquals(CommandResult.ACCEPTED, rig.link.stop(ControlSource.LocalUi))
        assertTrue(rig.runUntil(15_000) { it.motion == Motion.IDLE })
        rig.run(4_000)
        assertEquals(0, rig.count(CommandCode.SET_SPEED))
        assertTrue(rig.snapshot().safeForUpdate, "після STOP у черзі не лишилось команд руху: ${rig.snapshot()}")
    }

    @Test
    fun `a manual change from the screen drops the program command queued in the same tick`() {
        val rig = Rig()
        rig.run(500)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(ControlSource.Program, 50))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        rig.run(1)
        assertEquals(CommandResult.ACCEPTED, rig.link.setIncline(ControlSource.Program, 5))
        assertEquals(CommandResult.ACCEPTED, rig.link.setSpeed(ControlSource.LocalUi, 70))
        rig.run(2_000)
        assertEquals(0, rig.count(CommandCode.SET_INCLINE), "команда програми після ручної зміни з екрана")
        assertEquals(0, rig.treadmill.inclinePercent)
        assertTrue(rig.snapshot().automaticPaused)
    }

    @Test
    fun `physical Start on the keypad pauses the automatic source that is not starting right now`() {
        val app = ControlSource.External("com.example.app")
        val rig = Rig(TreadmillLink(policy = allowAll))
        rig.run(500)
        assertEquals(CommandResult.ACCEPTED, rig.link.start(app, 80))
        assertTrue(rig.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        assertEquals(CommandResult.ACCEPTED, rig.link.stop(app))
        assertTrue(rig.runUntil(20_000) { it.motion == Motion.IDLE })
        assertEquals(false, rig.snapshot().automaticPaused)
        rig.run(1_000)
        rig.treadmill.pressStart()
        assertTrue(rig.runUntil(2_000) { it.motion == Motion.COUNTDOWN })
        assertTrue(rig.snapshot().automaticPaused, "Старт кнопкою клавіатури — ручне втручання")
    }

    // ------------------------------------------------------------------------------------------
    // Ретест виправлень BUG-11/BUG-12 (c6e95b9): мутанти умов повтору START і очікування луни STOP
    // ------------------------------------------------------------------------------------------

    @Test
    fun `START is retried only after two calm frames - one calm frame is not enough`() {
        val link = TreadmillLink()
        var t = 0L
        repeat(10) {
            t += 120 * ms
            link.feed(status(0, 0), t)
        }
        assertEquals(CommandResult.ACCEPTED, link.start(ControlSource.LocalUi, 50))
        assertEquals(CommandCode.START, link.tx(t + 1 * ms))
        link.feed(status(0, 0), t + 250 * ms) // один кадр спокою, розрив 249 мс < echoMaxGapMs
        assertEquals(CommandCode.NONE, link.tx(t + 401 * ms), "лише 1 кадр спокою — ще не «не почула»")
        link.feed(status(0, 0), t + 450 * ms)
        assertEquals(CommandCode.START, link.tx(t + 601 * ms), "2 кадри спокою без розриву — повтор")
    }

    @Test
    fun `a 350 ms gap after START forbids the retry even though calm frames follow and the link stayed CONNECTED`() {
        val link = TreadmillLink()
        var t = 0L
        repeat(10) {
            t += 120 * ms
            link.feed(status(0, 0), t)
        }
        assertEquals(CommandResult.ACCEPTED, link.start(ControlSource.LocalUi, 50))
        assertEquals(CommandCode.START, link.tx(t + 1 * ms))
        // 350 мс тиші: у ній могли загубитися 01 і 02 (людина натиснула Стоп). Зв'язок ще CONNECTED.
        var f = t + 351 * ms
        assertEquals(Connection.CONNECTED, link.snapshot(f).connection)
        repeat(6) {
            link.feed(status(0, 0), f)
            f += 120 * ms
        }
        assertEquals(CommandCode.NONE, link.tx(t + 601 * ms))
        assertEquals(CommandCode.NONE, link.tx(t + 801 * ms))
        assertEquals(CommandCode.NONE, link.tx(t + 1_001 * ms))
    }

    @Test
    fun `after the last STOP retry the link still waits for the echo - a late 63 is ours, the app is not paused`() {
        val app = ControlSource.External("com.example.app")
        val link = TreadmillLink(policy = allowAll)
        var t = 0L
        var sec = 1
        fun feed(event: Int = 0) {
            t += 120 * ms
            if (t % (1_000 * ms) < 120 * ms) sec++
            link.feed(status(50, sec, event), t)
        }
        repeat(12) { feed() }
        assertEquals(CommandResult.ACCEPTED, link.setSpeed(app, 50))
        assertEquals(CommandCode.SET_SPEED, link.tx(t))
        feed()
        assertEquals(CommandCode.SET_SPEED, link.tx(t))
        feed()
        assertEquals(CommandResult.ACCEPTED, link.stop(app))
        val t0 = t
        assertEquals(CommandCode.STOP, link.tx(t0))
        repeat(3) { feed() } // луни немає
        assertEquals(CommandCode.STOP, link.tx(t0 + 401 * ms), "повтор STOP")
        repeat(2) { feed() } // t0 + 600
        assertEquals(CommandCode.NONE, link.tx(t), "після повтору — чекаємо луну")
        feed(event = 0x63) // запізніла луна на повтор
        assertEquals(false, link.snapshot(t).automaticPaused, "гальмування від нашого STOP — не ручне втручання")
    }
}
