package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.link.Connection
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.Transport
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Protocol
import org.junit.jupiter.api.Disabled
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 2: `LinkHost` у реальному часі — watchdog, перемикання транспорту,
 * `prepareForUpdate` і відновлення, гонки з викликами клієнтів. Тести з `@Disabled("BUG-…")`
 * падають на 7f49a19; опис — у звіті QA етапу 2. BUG-13 виправлено в a29d893.
 */
class QaLinkHostTest {
    private val ours = setOf("aa11")
    private val ui = Caller(10_001, "io.github.lakie.treadmill", ours)
    private val updater = Caller(10_002, "io.github.lakie.treadmill.updater", ours)

    /** Порт: кадр стану зі швидкістю [speed] кожні 120 мс (`null` — мовчить); записує передане. */
    private class Port(@Volatile var speed: Int?, val written: MutableList<ByteArray>) : Transport {
        @Volatile var closed = false
        private var next = System.nanoTime()
        private var sec = 0

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (closed) return -1
            val s = speed
            if (s == null || System.nanoTime() < next) {
                if (timeoutMs > 0) Thread.sleep(minOf(timeoutMs.toLong(), 10))
                return 0
            }
            next = System.nanoTime() + 120_000_000L
            sec++
            val f = ByteArray(Protocol.STATUS_FRAME_LENGTH)
            f[0] = Protocol.HEADER.toByte()
            f[3] = s.toByte()
            f[12] = if (s > 0) (sec / 8 % 60).toByte() else 0
            f[15] = Protocol.xor(f, 0, 15).toByte()
            f.copyInto(buffer)
            return f.size
        }

        override fun write(frame: ByteArray) {
            if (closed) throw IOException("закрито")
            written += frame
        }

        override fun close() {
            closed = true
        }
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    private fun commands(written: List<ByteArray>) = written.mapNotNull { CommandFrame.decode(it)?.command }.filter { it != CommandCode.NONE }

    /**
     * BUG-13 через хост: порт не відкривається (EACCES/EBUSY) — лінку немає, а `prepareForUpdate`
     * від агента повертає OK. Те саме у вікні watchdog (2 с після помилки читання).
     */
    @Test
    fun `BUG-13 prepareForUpdate is refused while the port cannot be opened`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { throw IOException("EACCES") }, TransportMode.TREADMILL, reopenDelayMs = 200)
        host.start()
        assertTrue(waitFor(1_000) { host.state().port.error != null })
        assertNotEquals(ResultCode.OK, host.prepareForUpdate(updater), "стан полотна невідомий")
        host.close()
    }

    /**
     * BUG-14 (minor): `switchMode` перевіряє «стоїть» і повертає OK, а старий лінк закриває пізніше,
     * у потоці хоста. Між цим `start` клієнта ще приймається старим лінком і, якщо такт TX
     * випаде раніше за teardown, START іде на справжню доріжку — а сервіс уже «на емуляторі» й
     * полотна не бачить. Кроки: доріжка стоїть → setTransportMode(EMULATOR) і одразу start(...)
     * з іншого потоку: start = OK.
     */
    @Disabled("BUG-14: після switchMode = OK старий лінк ще приймає start")
    @Test
    fun `BUG-14 once switchMode returned OK the old link accepts no start`() {
        var accepted = 0
        repeat(10) {
            val written = CopyOnWriteArrayList<ByteArray>()
            val core = ControlCore(ours, MemoryGrantStore())
            val host = LinkHost(core, { m -> if (m == TransportMode.EMULATOR) EmulatorTransport() else Port(0, written) }, TransportMode.TREADMILL)
            host.start()
            assertTrue(waitFor(3_000) { host.state().motion == Motion.IDLE })
            val t = core.requestControl(ui, ClientRole.UI, "ui").token
            assertEquals(ResultCode.OK, host.switchMode(TransportMode.EMULATOR))
            if (core.start(ui, t, 40, 0) == ResultCode.OK && host.mode == TransportMode.EMULATOR && host.emulator() == null) accepted++
            host.close()
        }
        assertEquals(0, accepted, "start прийнято старим лінком після перемикання")
    }

    @Test
    fun `prepareForUpdate at rest closes the port without a command, start is UNAVAILABLE, the link comes back after the recovery time`() {
        val written = CopyOnWriteArrayList<ByteArray>()
        val opened = AtomicInteger()
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { opened.incrementAndGet(); Port(0, written) }, TransportMode.TREADMILL, recoverAfterUpdateMs = 800)
        host.start()
        assertTrue(waitFor(6_000) { host.state().safeForUpdate }, "${host.state()}")
        val t = core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, host.prepareForUpdate(updater))
        assertTrue(waitFor(500) { !host.state().port.open })
        assertEquals(ResultCode.UNAVAILABLE, core.start(ui, t, 40, 0))
        assertEquals(ResultCode.UNAVAILABLE, core.setSpeed(ui, t, 40))
        assertTrue(waitFor(3_000) { opened.get() == 2 && host.state().connection == Connection.CONNECTED }, "відновлення після невдалого оновлення")
        Thread.sleep(500)
        host.close()
        assertEquals(emptyList(), commands(written), "оновлення і відновлення не шлють команд")
    }

    @Test
    fun `prepareForUpdate is refused while the belt moves and by a third party, nothing is closed`() {
        val written = CopyOnWriteArrayList<ByteArray>()
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { Port(50, written) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.MOVING })
        assertEquals(ResultCode.NOT_SAFE, host.prepareForUpdate(updater))
        assertEquals(ResultCode.NOT_ALLOWED, host.prepareForUpdate(Caller(10_500, "com.evil", setOf("ee"))))
        Thread.sleep(300)
        assertTrue(host.state().port.open)
        host.close()
        assertEquals(emptyList(), commands(written))
    }

    @Test
    fun `client calls from many threads during repeated mode switches and port errors - no exception, no STOP to any port`() {
        val written = CopyOnWriteArrayList<ByteArray>()
        val ports = CopyOnWriteArrayList<Port>()
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { m -> if (m == TransportMode.EMULATOR) EmulatorTransport() else Port(0, written).also { ports += it } }, TransportMode.TREADMILL, reopenDelayMs = 50)
        host.start()
        val errors = CopyOnWriteArrayList<Throwable>()
        val end = System.currentTimeMillis() + 4_000
        val workers = (0 until 4).map { w ->
            Thread {
                try {
                    val t = core.requestControl(ui, ClientRole.UI, "w$w").token
                    while (System.currentTimeMillis() < end) {
                        when ((0 until 5).random()) {
                            0 -> core.setSpeed(ui, t, 40)
                            1 -> host.state()
                            2 -> host.switchMode(if (host.mode == TransportMode.TREADMILL) TransportMode.EMULATOR else TransportMode.TREADMILL)
                            3 -> ports.lastOrNull()?.closed = true // обрив порту → watchdog
                            4 -> core.snapshot(System.nanoTime())
                        }
                        Thread.sleep(5)
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join(10_000) }
        host.close()
        assertEquals(emptyList(), errors.map { it.toString() })
        assertEquals(0, commands(written).count { it == CommandCode.STOP })
        assertEquals(emptyList(), commands(written), "жоден виклик start/stop не робився — команд бути не може")
    }

    @Test
    fun `a port silent for less than the probe time is not yet - no treadmill - prepareForUpdate is refused`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { Port(null, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(1_000) { host.state().port.open })
        assertEquals(false, host.state().silentPort)
        assertEquals(ResultCode.NOT_SAFE, host.prepareForUpdate(updater), "тиша ще коротша за ${StateView.SILENT_PORT_MS} мс")
        assertTrue(host.state().port.open)
        host.close()
    }

    @Test
    fun `from a moving emulator the switch to the real port is allowed - the emulator belt is not a person`() {
        val written = CopyOnWriteArrayList<ByteArray>()
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { m -> if (m == TransportMode.EMULATOR) EmulatorTransport() else Port(0, written) }, TransportMode.EMULATOR)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.IDLE })
        host.emulator()!!.keypad { it.pressStart() }
        assertTrue(waitFor(8_000) { host.state().motion == Motion.MOVING })
        assertEquals(ResultCode.OK, host.switchMode(TransportMode.TREADMILL))
        assertTrue(waitFor(3_000) { host.state().port.mode == TransportMode.TREADMILL && host.state().connection == Connection.CONNECTED })
        Thread.sleep(500)
        host.close()
        assertEquals(emptyList(), commands(written), "на справжній порт — жодної команди")
    }
}
