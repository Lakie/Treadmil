package io.github.lakie.treadmill.protocol

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeypadStatusParserTest {
    private val idle = hex("A5 00 00 00 00 00 00 00 00 00 00 00 00 00 00 A5")

    // Приклад з protocol.md: 4.0 км/год, нахил 0 %, 4:15, 208 м, 16 ккал.
    private val running = hex("A5 00 00 28 00 00 00 10 00 00 00 04 0F 02 08 9C")

    @Test
    fun `decodes the reference frame from protocol md`() {
        val s = requireNotNull(KeypadStatus.parse(running))
        assertEquals(40, s.speedTenthsKmh)
        assertEquals(0, s.inclinePercent)
        assertEquals(KeypadEvent.NONE, s.event)
        assertEquals(16, s.caloriesKcal)
        assertEquals(4, s.minutes)
        assertEquals(15, s.seconds)
        assertEquals(255, s.elapsedSeconds)
        assertEquals(208, s.distanceMeters)
        assertEquals(0, s.heartRateBpm)
    }

    @Test
    fun `decodes 16-bit speed and calories big-endian`() {
        val f = hex("A5 00 01 02 07 63 01 2C 54 00 07 3B 3B FF 63 00")
        f[15] = Protocol.xor(f, 0, 15).toByte()
        val s = requireNotNull(KeypadStatus.parse(f))
        assertEquals(258, s.speedTenthsKmh)
        assertEquals(7, s.inclinePercent)
        assertEquals(KeypadEvent.BRAKING, s.event)
        assertEquals(300, s.caloriesKcal)
        assertEquals(84, s.heartRateBpm)
        assertTrue(s.heartbeatIndicator)
        assertEquals(255 * 100 + 99, s.distanceMeters)
    }

    @Test
    fun `rejects bad checksum, wrong length and wrong header`() {
        val bad = running.copyOf().also { it[15] = 0 }
        assertNull(KeypadStatus.parse(bad))
        assertNull(KeypadStatus.parse(running.copyOf(15)))
        assertNull(KeypadStatus.parse(running.copyOf().also { it[0] = 0x5A }))
    }

    @Test
    fun `idle stream does not lock onto the phase that starts at the A5 checksum`() {
        // Хибна фаза: A5(CHK) A5(заголовок) 00×14 — XOR = 0 збігається з останнім байтом.
        val stream = idle.copyOfRange(15, 16) + idle + idle + idle
        val parser = KeypadStatusParser()
        val frames = parser.feed(stream)
        assertEquals(3, frames.size)
        frames.forEach { assertEquals(KeypadStatus.parse(idle), it) }
    }

    @Test
    fun `resynchronises after garbage, truncated and corrupted frames`() {
        val corrupted = running.copyOf().also { it[7] = 0x11 }
        val stream = hex("00 A5 A5 13") + running.copyOf(9) + idle + corrupted + running + hex("A5 00") + running + idle
        val parser = KeypadStatusParser()
        val frames = parser.feed(stream)
        assertEquals(listOf(idle, running, running, idle).map { KeypadStatus.parse(it) }, frames)
        assertTrue(parser.stats.candidatesRejected > 0)
        assertTrue(parser.stats.bytesDiscarded > 0)
    }

    @Test
    fun `first frame after loss of sync waits for the next header, then frames flow without delay`() {
        val parser = KeypadStatusParser()
        assertEquals(emptyList(), parser.feed(running))
        assertEquals(listOf(running, idle).map { KeypadStatus.parse(it) }, parser.feed(idle + hex("A5")))
        parser.reset()
        assertEquals(emptyList(), parser.feed(running.copyOfRange(1, 16) + running))
    }

    @Test
    fun `A5 inside data (16_5 km per h) is parsed`() {
        val f = hex("A5 00 00 A5 00 00 00 A5 00 00 00 00 00 00 00 00")
        f[15] = Protocol.xor(f, 0, 15).toByte()
        val frames = KeypadStatusParser().feed(idle + f + idle)
        assertEquals(3, frames.size)
        assertEquals(165, frames[1].speedTenthsKmh)
        assertEquals(165, frames[1].caloriesKcal)
    }

    @Test
    fun `chunked feeding gives the same frames as one-shot feeding`() {
        val stream = Dumps.stream(Dumps.file("2026-12-26-speed-buttons.frames.txt"), Dumps.Channel.A)
        val expected = KeypadStatusParser().feed(stream)
        val random = Random(42)
        val parser = KeypadStatusParser()
        val actual = ArrayList<KeypadStatus>()
        var pos = 0
        while (pos < stream.size) {
            val n = minOf(stream.size - pos, random.nextInt(1, 40))
            parser.feed(stream, pos, n) { actual += it }
            pos += n
        }
        assertEquals(expected, actual)
    }

    @Test
    fun `event codes map to events`() {
        assertEquals(KeypadEvent.NONE, KeypadEvent.fromCode(0))
        assertEquals(KeypadEvent.START, KeypadEvent.fromCode(1))
        assertEquals(KeypadEvent.STOP, KeypadEvent.fromCode(2))
        assertEquals(KeypadEvent.QUICK_STOP, KeypadEvent.fromCode(5))
        assertEquals(KeypadEvent.SPEED_PRESET, KeypadEvent.fromCode(12))
        assertEquals(KeypadEvent.BRAKING, KeypadEvent.fromCode(0x63))
        assertEquals(KeypadEvent.UNKNOWN, KeypadEvent.fromCode(0x42))
    }
}
