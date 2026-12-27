package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.link.Connection
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.Transport
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Protocol
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinkHostTest {
    private val ours = setOf("aa11")
    private val ui = Caller(10_001, "io.github.lakie.treadmill", ours)

    /** Порт, що віддає однаковий кадр стану кожні 120 мс (або мовчить) і записує все передане. */
    private class FakePort(private val speed: Int?, val written: MutableList<ByteArray>) : Transport {
        @Volatile var closed = false
        @Volatile var fail = false
        private var nextFrameAt = System.nanoTime()

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (closed) return -1
            if (fail) throw IOException("обрив")
            if (speed == null || System.nanoTime() < nextFrameAt) {
                Thread.sleep(minOf(timeoutMs.toLong(), 20))
                return 0
            }
            nextFrameAt = System.nanoTime() + 120_000_000L
            val f = frame(speed)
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

        private fun frame(speed: Int): ByteArray = ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
            it[0] = Protocol.HEADER.toByte()
            it[3] = speed.toByte()
            it[11] = 1
            it[15] = Protocol.xor(it, 0, 15).toByte()
        }
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
    }

    @Test
    fun `transport error - the host reopens the port and never writes a command`() {
        val written = CopyOnWriteArrayList<ByteArray>()
        val opened = AtomicInteger()
        val ports = CopyOnWriteArrayList<FakePort>()
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { opened.incrementAndGet(); FakePort(30, written).also { ports += it } }, TransportMode.TREADMILL, reopenDelayMs = 100)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.MOVING })
        ports.last().fail = true
        assertTrue(waitFor(3_000) { opened.get() >= 2 && host.state().connection == Connection.CONNECTED })
        host.close()
        Thread.sleep(300)
        val commands = written.mapNotNull { CommandFrame.decode(it)?.command }.filter { it != CommandCode.NONE }
        assertEquals(emptyList(), commands, "watchdog і закриття не шлють команд")
    }

    @Test
    fun `switching to the emulator is refused while the belt moves`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { FakePort(50, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.MOVING })
        assertEquals(ResultCode.NOT_IDLE, host.switchMode(TransportMode.EMULATOR))
        assertEquals(TransportMode.TREADMILL, host.mode)
        host.close()
    }

    @Test
    fun `switching at rest reopens on the emulator`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { m -> if (m == TransportMode.EMULATOR) EmulatorTransport() else FakePort(0, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.IDLE })
        assertEquals(ResultCode.OK, host.switchMode(TransportMode.EMULATOR))
        assertTrue(waitFor(3_000) { host.emulator() != null && host.state().connection == Connection.CONNECTED })
        assertEquals(TransportMode.EMULATOR, host.state().port.mode)
        host.close()
    }

    @Test
    fun `a silent port counts as no treadmill after the probe time, a port with frames does not`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val silent = LinkHost(core, { FakePort(null, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        silent.start()
        assertTrue(waitFor(1_000) { silent.state().port.open })
        assertEquals(false, silent.state().silentPort, "ще не минуло ${StateView.SILENT_PORT_MS} мс")
        assertTrue(waitFor(StateView.SILENT_PORT_MS + 2_000) { silent.state().silentPort })
        assertEquals(ResultCode.OK, silent.prepareForUpdate(Caller(1, "io.github.lakie.treadmill.updater", ours)))
        assertTrue(waitFor(2_000) { !silent.state().port.open }, "після prepareForUpdate порт закрито")
        silent.close()
    }

    @Test
    fun `emulator mode drives a full start and stop through the core`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { EmulatorTransport() }, TransportMode.EMULATOR)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.IDLE })
        val t = core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, core.start(ui, t, 40, 0))
        assertTrue(waitFor(10_000) { host.state().speedTenthsKmh == 40 }, "${host.state()}")
        assertEquals(ResultCode.OK, core.stop(ui, t))
        assertTrue(waitFor(15_000) { host.state().motion == Motion.IDLE })
        host.close()
    }

    private val program = Caller(10_001, "io.github.lakie.treadmill", ours)
    private val kino = Caller(10_050, "com.kinomap.app", setOf("bb22"))

    private fun grantedKino(): MemoryGrantStore = MemoryGrantStore().apply {
        grant(kino.packageName, kino.certSha256, Capability.CONTROL)
        grant(kino.packageName, kino.certSha256, Capability.START)
    }

    @Test
    fun `manual override survives a transport error - after reopen the program stays paused until the human resumes`() {
        val ports = CopyOnWriteArrayList<FakePort>()
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { FakePort(30, CopyOnWriteArrayList()).also { ports += it } }, TransportMode.TREADMILL, reopenDelayMs = 100)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.MOVING })
        val uiToken = core.requestControl(ui, ClientRole.UI, "ui").token
        val prog = core.requestControl(program, ClientRole.PROGRAM, "prog").token
        assertEquals(ResultCode.PAUSED, core.setSpeed(program, prog, 40), "новий лінк при русі — утримання автоматичних джерел")
        assertEquals(ResultCode.OK, core.resume(ui, uiToken))
        assertEquals(ResultCode.OK, core.setSpeed(program, prog, 40))
        assertEquals(ResultCode.OK, core.setSpeed(ui, uiToken, 50), "ручне втручання")
        assertEquals(ResultCode.PAUSED, core.setSpeed(program, prog, 60))
        ports.last().fail = true
        assertTrue(waitFor(3_000) { ports.size >= 2 && host.state().connection == Connection.CONNECTED && host.state().motion == Motion.MOVING })
        assertEquals(ResultCode.PAUSED, core.setSpeed(program, prog, 60), "після перевідкриття порту — досі пауза")
        assertEquals(ResultCode.PAUSED, core.setIncline(program, prog, 2))
        assertEquals(ResultCode.OK, core.resume(ui, uiToken))
        assertEquals(ResultCode.OK, core.setSpeed(program, prog, 60))
        host.close()
    }

    @Test
    fun `service restart while the belt moves - every automatic source is held until resume`() {
        val grants = grantedKino()
        // «Новий процес :link»: нове ядро, новий хост, полотно вже рухається.
        val core = ControlCore(ours, grants)
        val host = LinkHost(core, { FakePort(30, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.MOVING })
        val prog = core.requestControl(program, ClientRole.PROGRAM, "prog").token
        val ext = core.requestControl(kino, ClientRole.EXTERNAL, "kino")
        assertEquals(ResultCode.OK, ext.code)
        assertEquals(ResultCode.PAUSED, core.setSpeed(program, prog, 40))
        assertEquals(ResultCode.PAUSED, core.setSpeed(kino, ext.token, 40))
        assertEquals(true, host.state().automaticPaused, "UI бачить паузу і може показати «Продовжити»")
        assertEquals(ResultCode.OK, core.stop(kino, ext.token), "STOP від стороннього з дозволом — завжди")
        val uiToken = core.requestControl(ui, ClientRole.UI, "ui").token
        assertEquals(ResultCode.OK, core.resume(ui, uiToken))
        assertEquals(ResultCode.OK, core.setSpeed(kino, ext.token, 40))
        host.close()
    }

    @Test
    fun `a new link that sees the belt at rest lifts the hold by itself`() {
        val core = ControlCore(ours, grantedKino())
        val host = LinkHost(core, { FakePort(0, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(3_000) { host.state().motion == Motion.IDLE })
        val ext = core.requestControl(kino, ClientRole.EXTERNAL, "kino").token
        assertEquals(ResultCode.OK, core.start(kino, ext, 40, 0))
        host.close()
    }

    @Test
    fun `switching mode with no frames is allowed only on a silent port`() {
        val core = ControlCore(ours, MemoryGrantStore())
        val host = LinkHost(core, { m -> if (m == TransportMode.EMULATOR) EmulatorTransport() else FakePort(null, CopyOnWriteArrayList()) }, TransportMode.TREADMILL)
        host.start()
        assertTrue(waitFor(1_000) { host.state().port.open })
        assertEquals(ResultCode.NOT_IDLE, host.switchMode(TransportMode.EMULATOR), "кадрів немає, але порт ще не тихий")
        assertTrue(waitFor(StateView.SILENT_PORT_MS + 2_000) { host.state().silentPort })
        assertEquals(ResultCode.OK, host.switchMode(TransportMode.EMULATOR))
        host.close()
    }
}
