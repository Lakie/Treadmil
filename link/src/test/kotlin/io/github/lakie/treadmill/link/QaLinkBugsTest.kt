package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.Protocol
import io.github.lakie.treadmill.protocol.TreadmillLimits
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Disabled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 1: баги `:link`, знайдені під час QA. Кожен тест падає на коді 758320b
 * і тому вимкнений `@Disabled("BUG-…")`; опис і кроки — у звіті QA етапу 1 (Ламайло,
 * 2026-12-27) і в коментарях нижче.
 * Після виправлення прибрати `@Disabled` — тест має стати зеленим.
 */
class QaLinkBugsTest {
    private val kinomap = ControlSource.External("com.kinomap")
    private val allowAll = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }

    private fun startByKeypad(sim: Sim) {
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING }, "полотно не поїхало: ${sim.snapshot()}")
    }

    /** Стати одразу після кадру TX (Sim передає на кратних 200 мс): до наступного — 199 мс. */
    private fun alignJustAfterTx(sim: Sim) {
        while (sim.nowMs % 200 != 1L) sim.run(1)
    }

    // ------------------------------------------------------------------------------------------
    // BUG-1 (major): черга команд не очищається при ручному втручанні, release() і втраті зв'язку
    // і не обмежена. Уже прийняті кадри автоматичного джерела йдуть у порт після того, як арбітр
    // поставив джерело на паузу / джерело зникло / зв'язок LOST — і перебивають кнопку людини.
    // ------------------------------------------------------------------------------------------

    @Disabled("BUG-1: кадри програми в черзі перебивають кнопку клавіатури після паузи")
    @Test
    fun `BUG-1a keypad button pressed together with a program command wins - the queued program frames are dropped`() {
        val sim = Sim()
        startByKeypad(sim)
        sim.run(1_000)
        alignJustAfterTx(sim)
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.Program, 80))
        sim.treadmill.pressSpeedPreset(50) // людина тисне «5» в ту саму мить
        sim.run(2_000)
        assertTrue(sim.snapshot().automaticPaused, "програма на паузі")
        assertEquals(50, sim.treadmill.speedTenthsKmh, "ручна зміна має пріоритет над програмою (Р3a)")
    }

    @Disabled("BUG-1: release() не прибирає з черги кадри зниклого джерела")
    @Test
    fun `BUG-1b after release no more command frames of the vanished source are transmitted`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        startByKeypad(sim)
        repeat(10) { i -> assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(kinomap, 40 + i * 5)) }
        sim.run(200)
        sim.link.release(kinomap)
        val sentAtRelease = sim.sent.size
        sim.run(4_000)
        val after = sim.sent.drop(sentAtRelease + 1).filter { it.command != CommandCode.NONE }
        assertEquals(emptyList(), after.map { it.command to it.speedTenthsKmh }, "кадри після release()")
    }

    @Disabled("BUG-1: черга не обмежена — 30 рухів повзунка доходять до доріжки за 12 с")
    @Test
    fun `BUG-1c a burst of speed changes from the screen does not build a multi-second backlog`() {
        val sim = Sim()
        startByKeypad(sim)
        repeat(30) { i -> assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 40 + i)) }
        sim.run(1_500)
        assertEquals(69, sim.treadmill.speedTenthsKmh, "останнє значення має діяти за ~1 с")
        assertTrue(sim.sent.size < 200)
    }

    @Disabled("BUG-1: після LOST лінк і далі передає накопичені команди руху")
    @Test
    fun `BUG-1d no motion command is transmitted once the link is LOST`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        startByKeypad(sim)
        repeat(20) { i -> sim.link.setSpeed(kinomap, 40 + i) }
        sim.cableConnected = false // у житті: обрив лише RX, TX доходить до клавіатури
        assertTrue(sim.runUntil(5_000) { it.connection == Connection.LOST })
        val lostAt = sim.sent.size
        sim.run(10_000)
        val after = sim.sent.drop(lostAt).filter { it.command != CommandCode.NONE }
        assertEquals(emptyList(), after.map { it.command to it.speedTenthsKmh }, "команди руху наосліп")
    }

    // ------------------------------------------------------------------------------------------
    // BUG-2 (minor): власний STOP стороннього застосунку ставить його ж на паузу. Вікно
    // «STOP наш» — 3 с (stopAttributionMs), а гальмування від 4.0 км/год триває ~5 с (дамп
    // tx-speed40-incline3), від 22 км/год — ~26 с. Кадри 63 після 3 с вважаються кнопкою клавіатури.
    // ------------------------------------------------------------------------------------------

    @Disabled("BUG-2: кадри 63 нашого ж STOP після 3 с приписуються клавіатурі")
    @Test
    fun `BUG-2 own STOP of an external app from 5 km per h does not pause it`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(kinomap, 50))
        assertTrue(sim.runUntil(10_000) { it.startSequence.phase == StartPhase.DONE })
        sim.run(1_000)
        assertEquals(CommandResult.ACCEPTED, sim.link.stop(kinomap))
        assertTrue(sim.runUntil(15_000) { it.motion == Motion.IDLE })
        assertFalse(sim.snapshot().automaticPaused, "клавіатури ніхто не торкався")
        sim.run(3_500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(kinomap, 40))
    }

    // ------------------------------------------------------------------------------------------
    // BUG-3 (major, потрібна перевірка на доріжці): кадри SET_INCLINE несуть швидкість, а
    // SET_SPEED — нахил, обрізані лімітами профілю, а не поточні значення з кадрів. Команда
    // «змінити нахил» може неявно змінити швидкість (0.3 → 1.0 км/год; 12 → 8 км/год, коли
    // швидкість задали кнопками понад ліміт профілю), і навпаки. Чи застосовує клавіатура
    // поле швидкості з CMD 22 — не перевірено (у дампі tx-speed40-incline3 воно збігалося).
    // ------------------------------------------------------------------------------------------

    @Disabled("BUG-3: SET_INCLINE на 0.3 км/год несе швидкість 1.0 км/год")
    @Test
    fun `BUG-3a incline change right after the countdown carries the current 0_3 km per h, not 1_0`() {
        val sim = Sim()
        startByKeypad(sim)
        assertEquals(3, sim.snapshot().status?.speedTenthsKmh)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 4))
        sim.run(600)
        val frame = sim.sent.first { it.command == CommandCode.SET_INCLINE }
        assertEquals(3, frame.speedTenthsKmh, "зміна нахилу не повинна міняти швидкість")
    }

    @Disabled("BUG-3: ліміт профілю в SET_INCLINE тягне вниз швидкість, задану кнопками")
    @Test
    fun `BUG-3b incline change from the screen keeps the keypad speed above the profile limit`() {
        val sim = Sim()
        sim.link.setLimits(TreadmillLimits(10, 80, 0, 5))
        startByKeypad(sim)
        sim.treadmill.pressSpeedPreset(120) // кнопки лімітам не підлягають (Р3a)
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.setIncline(ControlSource.LocalUi, 3))
        sim.run(600)
        val incline = sim.sent.first { it.command == CommandCode.SET_INCLINE }
        assertEquals(120, incline.speedTenthsKmh, "SET_INCLINE не повинен знижувати швидкість до ліміту профілю")
    }

    @Disabled("BUG-3: ліміт профілю в SET_SPEED тягне вниз нахил, заданий кнопками")
    @Test
    fun `BUG-3c speed change from the screen carries the keypad incline above the profile limit`() {
        val sim = Sim()
        sim.link.setLimits(TreadmillLimits(10, 80, 0, 5))
        startByKeypad(sim)
        sim.treadmill.pressInclinePreset(9)
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 70))
        sim.run(600)
        val speed = sim.sent.first { it.command == CommandCode.SET_SPEED }
        assertEquals(9, speed.inclinePercent, "SET_SPEED не повинен знижувати нахил до ліміту профілю")
    }

    // ------------------------------------------------------------------------------------------
    // BUG-4 (minor): спокій для гейту не скидається на STALE. Р7.4: «валідні кадри ≥ 3 с».
    // Після паузи кадрів 0.5…3 с (STALE, не LOST) safeForUpdate = true вже з першим кадром.
    // ------------------------------------------------------------------------------------------

    @Disabled("BUG-4: після STALE лічильник спокою не починається заново")
    @Test
    fun `BUG-4 after a 1_5 s frame gap the gate needs another 3 s of valid frames`() {
        val sim = Sim()
        sim.run(5_000)
        assertTrue(sim.snapshot().safeForUpdate)
        sim.cableConnected = false
        sim.run(1_500)
        assertEquals(Connection.STALE, sim.snapshot().connection)
        sim.cableConnected = true
        assertTrue(sim.runUntil(1_000) { it.connection == Connection.CONNECTED })
        sim.run(300)
        assertFalse(sim.snapshot().safeForUpdate, "валідні кадри лише ~0.5 с, а не ≥ 3 с")
    }

    // ------------------------------------------------------------------------------------------
    // BUG-5 (major): виняток у слухачі (UI/сервіс) тихо вбиває потік LinkRunner. LinkRunner ловить
    // лише IOException: передача припиняється, onError не викликається, сервіс не знає, що треба
    // перевідкрити порт. stop(LocalUi) після цього повертає ACCEPTED, але кадр STOP ніхто не шле.
    // ------------------------------------------------------------------------------------------

    private class BytesTransport(private val frame: ByteArray) : Transport {
        val written = CopyOnWriteArrayList<ByteArray>()
        @Volatile var closed = false
        private var pos = 0

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (closed) return -1
            Thread.sleep(5)
            buffer[0] = frame[pos]
            pos = (pos + 1) % frame.size
            return 1
        }

        override fun write(frame: ByteArray) {
            if (closed) throw IOException("closed")
            written += frame
        }

        override fun close() {
            closed = true
        }
    }

    @Disabled("BUG-5: RuntimeException зі слухача зупиняє LinkRunner без onError")
    @Test
    fun `BUG-5 a throwing listener does not silently kill the link thread`() {
        val idle = ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
            it[0] = Protocol.HEADER.toByte()
            it[15] = Protocol.xor(it, 0, 15).toByte()
        }
        val link = TreadmillLink()
        link.addListener { throw IllegalStateException("помилка в UI") }
        val transport = BytesTransport(idle)
        val errorReported = CountDownLatch(1)
        val runner = LinkRunner(link, transport, onError = { errorReported.countDown() })
        runner.start()
        Thread.sleep(1_500)
        val before = transport.written.size
        Thread.sleep(1_000)
        val stillTransmitting = transport.written.size > before
        runner.close()
        assertTrue(stillTransmitting || errorReported.await(0, TimeUnit.MILLISECONDS), "лінк мовчки помер: ні кадрів, ні onError")
    }

    @Test
    fun `precondition for BUG-5 - a listener exception propagates out of onBytes`() {
        val link = TreadmillLink()
        var thrown: Throwable? = null
        link.addListener { throw IllegalStateException("помилка в UI") }
        val f = ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
            it[0] = Protocol.HEADER.toByte()
            it[15] = Protocol.xor(it, 0, 15).toByte()
        }
        try {
            repeat(3) { n -> link.onBytes(f, 0, f.size, n * 120_000_000L) }
        } catch (e: IllegalStateException) {
            thrown = e
        }
        assertTrue(thrown != null, "виняток слухача виходить з onBytes у LinkRunner")
    }

    // ------------------------------------------------------------------------------------------
    // BUG-10 (major, :updater SerialGate — Android, тут лише передумова): SerialGate мапить
    // `status == null && LOST` у NO_FRAMES, а NO_FRAMES на каналі dev = «ставити автоматично».
    // Але «кадрів не розібрано» ≠ «на лінії тиша»: (а) порт не відкрився (EACCES після звуження
    // прав Р7.5, EBUSY) → NO_FRAMES одразу; (б) порт читає ще й сервіс :app — два читачі одного tty
    // ділять байти, і зонд не збирає жодного кадру, хоча полотно їде. Тест показує (б) на рівні лінку.
    // ------------------------------------------------------------------------------------------

    @Test
    fun `precondition for BUG-10 - a second reader on the same tty sees no frames while the belt is moving`() {
        val treadmill = io.github.lakie.treadmill.emulator.VirtualTreadmill()
        val ms = 1_000_000L
        treadmill.pressStart()
        treadmill.drain(6_000 * ms) {}
        treadmill.pressSpeedPreset(80)
        treadmill.drain(7_000 * ms) {}
        assertEquals(io.github.lakie.treadmill.emulator.VirtualTreadmill.Phase.RUNNING, treadmill.phase)
        // Зонд SerialGate: 4.5 с читання, байти навпіл із сервісом :app (шматками по 1–3 байти, по черзі).
        val probe = TreadmillLink()
        val random = kotlin.random.Random(1)
        var mine = false
        var left = 0
        var bytesSeen = 0
        var t = 7_000L
        while (t < 11_500L) {
            t++
            treadmill.drain(t * ms) { b ->
                if (left == 0) { mine = !mine; left = random.nextInt(1, 4) }
                left--
                if (mine) { bytesSeen++; probe.onBytes(byteArrayOf(b.value), 0, 1, b.atNanos) }
            }
        }
        val s = probe.snapshot(t * ms)
        assertTrue(bytesSeen > 200, "зонд отримав байти: $bytesSeen")
        assertNull(s.status, "жодного кадру не розібрано")
        assertEquals(Connection.LOST, s.connection)
        // SerialGate.probe(): `s.status == null && s.connection == LOST -> NO_FRAMES` → dev ставить одразу,
        // хоча полотно їде на 8 км/год.
        assertEquals(80, treadmill.speedTenthsKmh)
    }
}
