package io.github.lakie.treadmill.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioTest {
    @Test
    fun `opus control header - size bytes, trims, extension`() {
        // 0x7FE0 prefix, no flags, size 3
        val simple = Fixtures.hex("7fe003" + "f8aabb")
        assertEquals(listOf("f8aabb"), OpusInTs.packets(simple).map { it.toHex() })
        // size 255+2 (0xFF 0x02), start+end trim (flags 0x18), two packets
        val big = ByteArray(257) { 0xF8.toByte() }
        val payload = Fixtures.hex("7ff8ff02" + "0001" + "0002") + big + Fixtures.hex("7fe401" + "02" + "abcd" + "fc")
        val packets = OpusInTs.packets(payload)
        assertEquals(2, packets.size)
        assertEquals(257, packets[0].size)
        assertEquals("fc", packets[1].toHex())
    }

    @Test
    fun `opus truncated payload stops cleanly`() {
        assertTrue(OpusInTs.packets(Fixtures.hex("7fe00af8")).isEmpty())
        assertTrue(OpusInTs.packets(Fixtures.hex("1234")).isEmpty())
    }

    @Test
    fun `opus packet duration from TOC`() {
        assertEquals(20_000L, OpusInTs.packetDurationUs(byteArrayOf(0xF8.toByte()))) // CELT FB 20 ms, 1 frame
        assertEquals(40_000L, OpusInTs.packetDurationUs(byteArrayOf(0xF9.toByte()))) // code 1: 2 frames
        assertEquals(10_000L, OpusInTs.packetDurationUs(byteArrayOf(0x00))) // SILK NB 10 ms
        assertEquals(60_000L, OpusInTs.packetDurationUs(byteArrayOf(0xFB.toByte(), 0x03))) // code 3: 3 x 20 ms
    }

    @Test
    fun `OpusHead and csd`() {
        val head = OpusInTs.opusHead(2, 312)
        assertEquals("4f707573486561640102380180bb000000000000".substring(0, 38), head.toHex())
        assertEquals(19, head.size)
        assertEquals("a02e630000000000", OpusInTs.csdNanos(6_500_000).toHex())
        assertEquals(6_500_000L, OpusInTs.preSkipNanos(312))
    }

    @Test
    fun `ADTS header and AudioSpecificConfig`() {
        // AAC-LC, 48 kHz (index 3), stereo, frame length 10, protection absent
        val h = Adts.header(Fixtures.hex("fff14c80015ffc" + "aabbcc"), 0)
        assertNotNull(h)
        assertEquals(2, h.objectType)
        assertEquals(48000, h.sampleRate)
        assertEquals(2, h.channelConfig)
        assertEquals(10, h.frameLength)
        assertEquals("1190", h.audioSpecificConfig().toHex())
        assertEquals(21_333L, h.durationUs)
        val frames = Adts.frames(Fixtures.hex("fff14c80015ffc" + "aabbcc" + "fff14c80015ffc" + "010203"))
        assertEquals(listOf("aabbcc", "010203"), frames.map { it.second.toHex() })
        assertNull(Adts.header(Fixtures.hex("00f14c80015ffc"), 0))
    }

    @Test
    fun `PTS unwrap across the 33-bit boundary`() {
        val u = PtsUnwrapper()
        val wrap = 1L shl 33
        assertEquals(wrap - 90, u.unwrap(wrap - 90))
        assertEquals(wrap + 10, u.unwrap(10))
        assertEquals(wrap - 5, u.unwrap(wrap - 5)) // small step back (audio vs video) stays near
        u.reset()
        assertEquals(1_000_000L, u.toMicros(90_000))
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
