package io.github.lakie.treadmill.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CommandFrameTest {
    // Кадри з tools/console-tx/tx.sh, які клавіатура прийняла (docs/protocol/bodi-apk-analysis.md).
    @Test
    fun `encodes frames sent by tx sh byte for byte`() {
        assertEquals("A5 A8 00 00 00 00 00 00 00 00 00 0D", Commands.idle().encode().toHexString())
        assertEquals("A5 A8 00 00 00 02 00 00 00 00 00 0F", Commands.stop().encode().toHexString())
        assertEquals("A5 A8 00 0A 00 01 00 00 00 00 00 06", Commands.start(10).encode().toHexString())
        assertEquals("A5 A8 00 0A 00 00 00 00 00 00 00 07", Commands.idle(10).encode().toHexString())
        assertEquals("A5 A8 00 0A 00 15 00 00 00 00 00 12", Commands.setSpeed(10, 0).encode().toHexString())
        assertEquals("A5 A8 00 28 00 15 00 00 00 00 00 30", Commands.setSpeed(40, 0).encode().toHexString())
        assertEquals("A5 A8 00 28 03 16 00 00 00 00 00 30", Commands.setIncline(40, 3).encode().toHexString())
        assertEquals("A5 A8 00 28 00 16 00 00 00 00 00 33", Commands.setIncline(40, 0).encode().toHexString())
    }

    @Test
    fun `encodes all fields big-endian with xor`() {
        val f = CommandFrame(
            speedTenthsKmh = 0x0102, inclinePercent = 7, commandCode = 21,
            minutes = 12, seconds = 34, distanceField = 0x0304, heartRateBpm = 120,
        ).encode()
        assertEquals("A5 A8 01 02 07 15 0C 22 03 04 78", f.copyOf(11).toHexString())
        assertEquals(Protocol.xor(f, 0, 11), f[11].toInt() and 0xFF)
    }

    @Test
    fun `decode is the inverse of encode`() {
        val frame = CommandFrame(123, 4, CommandCode.SET_INCLINE)
        assertEquals(frame, CommandFrame.decode(frame.encode()))
        assertEquals(CommandCode.SET_INCLINE, frame.command)
        assertNull(CommandFrame.decode(frame.encode().also { it[11] = 0 }))
        assertNull(CommandFrame.decode(hex("A5 A7 00 00 00 00 00 00 00 00 00 02")))
    }

    @Test
    fun `rejects values that do not fit into the frame`() {
        assertFailsWith<IllegalArgumentException> { CommandFrame(-1, 0, CommandCode.NONE) }
        assertFailsWith<IllegalArgumentException> { CommandFrame(0x10000, 0, CommandCode.NONE) }
        assertFailsWith<IllegalArgumentException> { CommandFrame(0, 256, CommandCode.NONE) }
        assertFailsWith<IllegalArgumentException> { CommandFrame(0, 0, 0, heartRateBpm = 300) }
        assertFailsWith<IllegalArgumentException> { CommandFrame(0, 0, 0, type = 0x00) }
    }

    @Test
    fun `commands clamp speed and incline to limits`() {
        val limits = TreadmillLimits(minSpeedTenthsKmh = 10, maxSpeedTenthsKmh = 60, minInclinePercent = 0, maxInclinePercent = 6)
        assertEquals(60, Commands.setSpeed(999, 0, limits).speedTenthsKmh)
        assertEquals(10, Commands.setSpeed(3, 0, limits).speedTenthsKmh)
        assertEquals(6, Commands.setIncline(40, 15, limits).inclinePercent)
        assertEquals(0, Commands.setIncline(40, -3, limits).inclinePercent)
        assertEquals(220, Commands.setSpeed(5000, 0).speedTenthsKmh)
        assertEquals(15, Commands.setIncline(40, 99).inclinePercent)
        assertEquals(Commands.idle(220, 15), Commands.idle(5000, 99))
        assertEquals(Commands.idle(), Commands.idle(-5, -1))
        assertEquals(10, Commands.idle(3).speedTenthsKmh)
    }

    @Test
    fun `limits narrowing never widens the envelope`() {
        val profile = TreadmillLimits(5, 300, 0, 40)
        val narrowed = TreadmillLimits.DEFAULT.narrowedBy(profile)
        assertEquals(TreadmillLimits(10, 220, 0, 15), narrowed)
        assertFailsWith<IllegalArgumentException> { TreadmillLimits(0, 10, 0, 1) }
        assertFailsWith<IllegalArgumentException> { TreadmillLimits(20, 10, 0, 1) }
    }

    @Test
    fun `command parser resyncs on a stream with garbage`() {
        val idle = Commands.idle().encode()
        val start = Commands.start(10).encode()
        // Без синхронізації потрібні два кадри поспіль: idle перед обрізаним start губиться.
        val stream = hex("07 A5 A8 00") + idle + start.copyOf(5) + start + idle + idle
        val frames = CommandFrameParser().feed(stream)
        assertEquals(listOf(Commands.start(10), Commands.idle(), Commands.idle()), frames)
    }
}
