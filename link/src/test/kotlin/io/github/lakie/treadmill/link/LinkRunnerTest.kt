package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinkRunnerTest {
    private class FakeTransport : Transport {
        val written = CopyOnWriteArrayList<ByteArray>()
        @Volatile var closed = false
        @Volatile var failReads = false

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (closed) return -1
            if (failReads) throw IOException("обрив")
            Thread.sleep(timeoutMs.toLong())
            return 0
        }

        override fun write(frame: ByteArray) {
            check(!closed) { "запис після close()" }
            written += frame
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `runner transmits a frame every 200 ms and close writes nothing`() {
        val transport = FakeTransport()
        val runner = LinkRunner(TreadmillLink(), transport)
        runner.start()
        Thread.sleep(1_100)
        runner.close()
        val count = transport.written.size
        assertTrue(count in 4..8, "кадрів за ~1.1 с: $count")
        assertTrue(transport.written.all { CommandFrame.decode(it)?.command == CommandCode.NONE })
        Thread.sleep(300)
        assertEquals(count, transport.written.size, "після close() — жодного запису")
    }

    @Test
    fun `transport error stops the runner without STOP and reports the error`() {
        val transport = FakeTransport()
        val latch = CountDownLatch(1)
        val runner = LinkRunner(TreadmillLink(), transport, onError = { latch.countDown() })
        runner.start()
        Thread.sleep(300)
        transport.failReads = true
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val count = transport.written.size
        Thread.sleep(400)
        assertEquals(count, transport.written.size)
        assertTrue(transport.written.none { CommandFrame.decode(it)?.command == CommandCode.STOP })
        runner.close()
    }
}
