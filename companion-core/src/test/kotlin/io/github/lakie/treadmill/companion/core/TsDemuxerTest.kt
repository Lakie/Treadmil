package io.github.lakie.treadmill.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TsDemuxerTest {
    private fun demux(data: ByteArray, chunk: Int = data.size): Fixtures.Collect {
        val c = Fixtures.Collect()
        val d = TsDemuxer(c)
        var i = 0
        while (i < data.size) {
            val n = minOf(chunk, data.size - i)
            d.feed(data, i, n)
            i += n
        }
        d.flush()
        return c
    }

    @Test
    fun `opus fixture - program, 20 video AUs, 31 opus PES, PTS`() {
        val c = demux(Fixtures.bytes("opus.ts"))
        assertEquals(listOf(mapOf(0x41 to EsKind.H264, 0x42 to EsKind.OPUS)), c.programs)
        val video = c.pes.filter { it.kind == EsKind.H264 }
        val audio = c.pes.filter { it.kind == EsKind.OPUS }
        assertEquals(20, video.size)
        assertEquals(31, audio.size)
        assertEquals(324_000_000L, video.first().pts90k)
        assertEquals(324_000_000L, audio.first().pts90k)
        assertEquals(324_002_999L, video[1].pts90k)
        assertTrue(c.discontinuities.isEmpty())
    }

    @Test
    fun `aac fixture`() {
        val c = demux(Fixtures.bytes("aac.ts"))
        assertEquals(mapOf(0x41 to EsKind.H264, 0x42 to EsKind.AAC_ADTS), c.programs.single())
        assertEquals(20, c.pes.count { it.kind == EsKind.H264 })
        assertEquals(30, c.pes.count { it.kind == EsKind.AAC_ADTS })
    }

    @Test
    fun `chunking does not matter`() {
        val data = Fixtures.bytes("opus.ts")
        val whole = demux(data)
        for (chunk in listOf(1, 7, 187, 188, 189, 1000)) {
            val c = demux(data, chunk)
            assertEquals(whole.pes.size, c.pes.size, "chunk $chunk")
            for (i in whole.pes.indices) {
                assertTrue(whole.pes[i].data.contentEquals(c.pes[i].data), "chunk $chunk pes $i")
            }
        }
    }

    @Test
    fun `audio PES with known length is emitted without waiting for the next one`() {
        val data = Fixtures.bytes("opus.ts")
        val c = Fixtures.Collect()
        val d = TsDemuxer(c)
        d.feed(data) // no flush
        assertEquals(31, c.pes.count { it.kind == EsKind.OPUS })
        assertEquals(20, c.pes.count { it.kind == EsKind.H264 }) // small video PES carry their length too
    }

    @Test
    fun `video PES without length waits for the next PES start`() {
        val data = Fixtures.bytes("opus.ts").copyOf()
        // zero the PES_packet_length of every video PES, as mpegtsmux does for frames >= 64 KiB
        for (i in data.indices step 188) {
            val pid = ((data[i + 1].toInt() and 0x1F) shl 8) or (data[i + 2].toInt() and 0xFF)
            if (pid == 0x41 && data[i + 1].toInt() and 0x40 != 0) {
                val off = payloadOffset(data, i)
                data[off + 4] = 0
                data[off + 5] = 0
            }
        }
        val c = Fixtures.Collect()
        TsDemuxer(c).feed(data)
        assertEquals(19, c.pes.count { it.kind == EsKind.H264 })
        assertEquals(31, c.pes.count { it.kind == EsKind.OPUS })
    }

    @Test
    fun `garbage before and inside the stream - resync`() {
        val data = Fixtures.bytes("opus.ts")
        // garbage with a stray 0x47 before the stream, and two bytes inserted inside packet 40
        val cut = 188 * 40 + 50
        val noisy = byteArrayOf(1, 2, 3, 0x47, 9) + data.copyOfRange(0, cut) + byteArrayOf(5, 5) + data.copyOfRange(cut, data.size)
        val clean = demux(data)
        val c = demux(noisy)
        assertTrue(c.discontinuities.isNotEmpty())
        assertTrue(c.pes.size in clean.pes.size - 3 until clean.pes.size, "lost only the damaged PES: ${c.pes.size}")
        // everything that came out is byte-identical to the clean run
        val cleanData = clean.pes.map { it.data.toList() }
        assertTrue(c.pes.all { it.data.toList() in cleanData })
    }

    @Test
    fun `lost packet - continuity error drops the PES`() {
        val data = Fixtures.bytes("opus.ts")
        // remove one packet in the middle of the stream
        val cut = data.copyOfRange(0, 188 * 30) + data.copyOfRange(188 * 31, data.size)
        val c = demux(cut)
        assertTrue(c.discontinuities.isNotEmpty())
        assertTrue(c.pes.size < demux(data).pes.size)
    }

    @Test
    fun `corrupted PAT is ignored by CRC`() {
        val data = Fixtures.bytes("opus.ts").copyOf()
        // first packet is PAT; flip a byte of its program loop
        val sec = payloadOffset(data, 0) + 1
        data[sec + 9] = (data[sec + 9].toInt() xor 0x01).toByte()
        val c = demux(data.copyOfRange(0, 188 * 3))
        assertTrue(c.programs.isEmpty())
    }

    @Test
    fun `crc of a valid section is zero`() {
        val data = Fixtures.bytes("opus.ts")
        val ptr = payloadOffset(data, 0) + 1
        val len = ((data[ptr + 1].toInt() and 0x0F) shl 8) or (data[ptr + 2].toInt() and 0xFF)
        assertEquals(0, Crc32Mpeg.compute(data, ptr, 3 + len))
    }

    @Test
    fun `PTS decoding`() {
        // 0x21 0x00 0x01 0x00 0x01 encodes PTS 0; marker bits set
        assertEquals(0L, TsDemuxer.readTimestamp(byteArrayOf(0x21, 0x00, 0x01, 0x00, 0x01), 0))
        // max 33-bit value
        val max = byteArrayOf(0x2F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertEquals((1L shl 33) - 1, TsDemuxer.readTimestamp(max, 0))
    }

    @Test
    fun `joining mid-stream starts at a PUSI and finds the program`() {
        val c = demux(Fixtures.bytes("join-midstream.ts"))
        assertNotNull(c.programs.firstOrNull())
        assertTrue(c.pes.any { it.kind == EsKind.H264 })
        assertTrue(c.pes.any { it.kind == EsKind.OPUS })
    }

    private fun payloadOffset(d: ByteArray, p: Int): Int {
        val afc = (d[p + 3].toInt() shr 4) and 3
        return if (afc and 2 != 0) p + 5 + (d[p + 4].toInt() and 0xFF) else p + 4
    }
}
