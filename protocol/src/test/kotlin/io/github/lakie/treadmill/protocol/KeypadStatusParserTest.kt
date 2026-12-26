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
        // Хибна фаза: A5(CHK) A5(заголовок) 00×14 — XOR = 0 збігається з останнім байтом; відсікає b1 == 0.
        val stream = idle.copyOfRange(15, 16) + idle + idle + idle
        val parser = KeypadStatusParser()
        val frames = parser.feed(stream)
        assertEquals(3, frames.size)
        frames.forEach { assertEquals(KeypadStatus.parse(idle), it) }
    }

    @Test
    fun `resynchronises after garbage, truncated and corrupted frames`() {
        val corrupted = running.copyOf().also { it[7] = 0x11 }
        val stream = hex("00 A5 A5 13") + running.copyOf(9) + corrupted + idle + running + idle
        val parser = KeypadStatusParser()
        val frames = parser.feed(stream)
        assertEquals(listOf(idle, running, idle).map { KeypadStatus.parse(it) }, frames)
        assertTrue(parser.stats.candidatesRejected > 0)
        assertTrue(parser.stats.bytesDiscarded > 0)
    }

    @Test
    fun `after loss of sync two frames in the same phase are required, then frames flow one by one`() {
        val parser = KeypadStatusParser()
        assertEquals(emptyList(), parser.feed(running))
        assertEquals(listOf(running, idle).map { KeypadStatus.parse(it) }, parser.feed(idle))
        assertEquals(listOf(KeypadStatus.parse(running)), parser.feed(running))
        parser.reset()
        assertEquals(emptyList(), parser.feed(running))
    }

    @Test
    fun `format invariants reject frames with a valid checksum`() {
        fun withChecksum(f: ByteArray) = f.also { it[15] = Protocol.xor(it, 0, 15).toByte() }
        val ok = running.copyOf()
        assertTrue(KeypadStatus.isValidFrame(ok))
        assertNull(KeypadStatus.parse(withChecksum(ok.copyOf().also { it[1] = 1 })), "b1 != 0")
        assertNull(KeypadStatus.parse(withChecksum(ok.copyOf().also { it[9] = 1 })), "b9 != 0")
        assertNull(KeypadStatus.parse(withChecksum(ok.copyOf().also { it[12] = 60 })), "секунди > 59")
        assertNull(KeypadStatus.parse(withChecksum(ok.copyOf().also { it[14] = 100 })), "b14 > 99")
        val unknownEvent = withChecksum(ok.copyOf().also { it[5] = 0x42 })
        assertTrue(!KeypadStatus.isValidFrame(unknownEvent), "невідомий код події — не для пошуку синхронізації")
        assertEquals(KeypadEvent.UNKNOWN, KeypadStatus.parse(unknownEvent)?.event)
    }

    @Test
    fun `unknown event code is rejected while searching but delivered as UNKNOWN once synchronized`() {
        val unknown = running.copyOf().also { it[5] = 0x42; it[15] = Protocol.xor(it, 0, 15).toByte() }
        val synced = KeypadStatusParser().feed(idle + idle + unknown + idle)
        assertEquals(4, synced.size)
        assertEquals(KeypadEvent.UNKNOWN, synced[2].event)
        assertEquals(0x42, synced[2].eventCode)

        val searching = KeypadStatusParser().feed(unknown + idle + idle)
        assertEquals(listOf(idle, idle).map { KeypadStatus.parse(it) }, searching)
    }

    @Test
    fun `first valid frame is kept when the second candidate is corrupted and the phase is confirmed later`() {
        val corrupted = idle.copyOf().also { it[6] = 0x33 }
        val frames = KeypadStatusParser().feed(running + corrupted + idle + running)
        assertEquals(listOf(running, idle, running).map { KeypadStatus.parse(it) }, frames)
    }

    /** Кадри з реалістичним часом: байти через 5 мс, між кадрами пауза 40 мс; по байту на читання. */
    private fun feedWithTiming(parser: KeypadStatusParser, frame: ByteArray, shift: Int, repeats: Int): List<KeypadStatus> {
        val out = ArrayList<KeypadStatus>()
        var t = 0L
        val ms = 1_000_000L
        fun byteAt(b: Byte) {
            parser.feed(byteArrayOf(b), 0, 1, t) { out += it }
            t += 5 * ms
        }
        for (i in shift until frame.size) byteAt(frame[i])
        repeat(repeats) {
            t += 40 * ms
            frame.forEach(::byteAt)
        }
        return out
    }

    @Test
    fun `identical frames with pulse 165 and no onGap calls - timestamps alone give zero false frames`() {
        // Пульс 165 (b8 = A5), дистанція < 2300 м: зсув від b8 проходить XOR і всі інваріанти
        // (b5 хибної фази = сотні метрів — «відомий» код), тож без часу потік неоднозначний.
        val f = hex("A5 00 00 50 03 00 00 2A A5 00 07 05 0A 0C 22 00")
        f[15] = Protocol.xor(f, 0, 15).toByte()
        assertTrue(KeypadStatus.isValidFrame(f.copyOfRange(8, 16) + f.copyOfRange(0, 8)), "передумова: хибна фаза валідна")
        val expected = requireNotNull(KeypadStatus.parse(f))
        for (shift in 0 until Protocol.STATUS_FRAME_LENGTH) {
            val frames = feedWithTiming(KeypadStatusParser(), f, shift, 40)
            assertTrue(frames.size >= 39, "зсув $shift: лише ${frames.size} кадрів")
            frames.forEach { assertEquals(expected, it, "зсув $shift: хибний кадр") }
        }
    }


    /** Кадр, у якого `A5` у b3 (16.5 км/год), b7 (165 ккал), b8 (пульс 165) і b13 (16.5 км). */
    private fun frameWithA5InData(): ByteArray {
        val f = hex("A5 00 00 A5 05 00 00 A5 A5 00 07 0C 22 A5 32 00")
        f[15] = Protocol.xor(f, 0, 15).toByte()
        return f
    }

    @Test
    fun `identical frames with A5 in data - only the true phase for every start offset`() {
        val f = frameWithA5InData()
        val expected = requireNotNull(KeypadStatus.parse(f))
        for (shift in 0 until Protocol.STATUS_FRAME_LENGTH) {
            val stream = f.copyOfRange(shift, f.size) + (1..50).fold(ByteArray(0)) { acc, _ -> acc + f }
            val frames = KeypadStatusParser().feed(stream)
            assertTrue(frames.size >= 49, "зсув $shift: лише ${frames.size} кадрів")
            frames.forEach { assertEquals(expected, it, "зсув $shift: хибна фаза") }
        }
    }

    @Test
    fun `gap at the frame boundary pulls the parser out of a phase the invariants cannot reject`() {
        // 16.5 км/год, нахил 0, секунди 0, без пульсу: зсув від b3 проходить і XOR, і всі
        // інваріанти, а в потоці однакових кадрів — і вимогу двох кадрів поспіль.
        val f = hex("A5 00 00 A5 00 00 00 10 00 00 00 0A 00 01 02 00")
        f[15] = Protocol.xor(f, 0, 15).toByte()
        val falsePhase = f.copyOfRange(3, 16) + f.copyOfRange(0, 3)
        assertTrue(KeypadStatus.isValidFrame(falsePhase), "передумова тесту: хибна фаза валідна")
        val expected = requireNotNull(KeypadStatus.parse(f))

        // Без пауз парсер може захопити хибну фазу...
        val noGaps = KeypadStatusParser().feed(f.copyOfRange(3, 16) + (1..20).fold(ByteArray(0)) { acc, _ -> acc + f })
        assertTrue(noGaps.any { it != expected }, "очікувався захоплений хибний зсув без пауз")

        // ...а пауза між кадрами (як на справжньому лінку) його виправляє.
        val parser = KeypadStatusParser()
        val frames = ArrayList<KeypadStatus>()
        parser.feed(f, 3, 13) { frames += it }
        repeat(20) {
            parser.onGap()
            parser.feed(f, 0, f.size) { frames += it }
        }
        assertEquals(20, frames.size)
        frames.forEach { assertEquals(expected, it) }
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
