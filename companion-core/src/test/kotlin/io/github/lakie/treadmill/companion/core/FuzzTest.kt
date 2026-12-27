package io.github.lakie.treadmill.companion.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Garbage must never throw out of the demuxer / dispatcher / parsers (the stream thread would die). */
class FuzzTest {
    private val sink = object : StreamSink {
        override fun onVideoConfig(config: H264Config) {
            assertTrue(config.width in 1..SpsParser.MAX_WIDTH && config.height in 1..SpsParser.MAX_HEIGHT)
        }

        override fun onVideo(au: ByteArray, ptsUs: Long, keyFrame: Boolean) {}

        override fun onAudioConfig(format: AudioFormat) {}

        override fun onAudio(frame: AudioFrame) {}
    }

    private fun feedChunked(d: StreamDispatcher, data: ByteArray, rnd: Random) {
        var i = 0
        while (i < data.size) {
            val n = minOf(1 + rnd.nextInt(2000), data.size - i)
            d.feed(data, i, n)
            i += n
        }
    }

    @Test
    fun `PAT with adaptation field filling the whole packet (afc=3, afLen=183, pusi=1)`() {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47
        p[1] = 0x40 // pusi, PID 0
        p[2] = 0x00
        p[3] = 0x30 // afc = 3
        p[4] = 183.toByte()
        val c = Fixtures.Collect()
        TsDemuxer(c).feed(p + p.also { it[3] = 0x31 })
        assertTrue(c.programs.isEmpty())
    }

    @Test
    fun `pointer field pointing past the packet`() {
        val data = Fixtures.bytes("opus.ts").copyOf()
        val afc = (data[3].toInt() shr 4) and 3
        val payload = if (afc and 2 != 0) 5 + (data[4].toInt() and 0xFF) else 4
        data[payload] = 0xFF.toByte()
        val c = Fixtures.Collect()
        TsDemuxer(c).feed(data, 0, 188 * 3)
        assertTrue(c.programs.isEmpty())
    }

    @Test
    fun `random bytes`() {
        val rnd = Random(1)
        repeat(200) {
            val d = StreamDispatcher(sink)
            val junk = rnd.nextBytes(rnd.nextInt(1, 20_000))
            // sprinkle sync bytes on the packet grid so the packet parser actually runs
            for (k in junk.indices step 188) junk[k] = 0x47
            feedChunked(d, junk, rnd)
        }
    }

    @Test
    fun `mutated fixtures`() {
        val rnd = Random(2)
        for (name in listOf("opus.ts", "aac.ts", "join-midstream.ts")) {
            val clean = Fixtures.bytes(name)
            repeat(300) {
                val data = clean.copyOf()
                repeat(1 + rnd.nextInt(40)) { data[rnd.nextInt(data.size)] = rnd.nextInt(256).toByte() }
                if (rnd.nextInt(4) == 0) {
                    // truncate / duplicate a slice
                    val a = rnd.nextInt(data.size)
                    val b = minOf(data.size, a + rnd.nextInt(2000))
                    feedChunked(StreamDispatcher(sink), data.copyOfRange(0, a) + data.copyOfRange(a, b) + data.copyOfRange(a, data.size), rnd)
                } else {
                    feedChunked(StreamDispatcher(sink), data, rnd)
                }
            }
        }
    }

    @Test
    fun `parsers on random input`() {
        val rnd = Random(3)
        repeat(5_000) {
            val b = rnd.nextBytes(rnd.nextInt(0, 64))
            if (b.isNotEmpty()) b[0] = ((b[0].toInt() and 0xE0) or 7).toByte()
            SpsParser.parse(b)
            OpusInTs.packets(b)
            Adts.frames(b)
            AnnexB.nalUnits(b)
            VideoGate().accept(b)
            try {
                ControlCodec.parseServer(String(b, Charsets.ISO_8859_1))
            } catch (_: ControlCodec.BadMessage) {
            }
        }
    }

    @Test
    fun `SPS with absurd size is rejected without overflow`() {
        // baseline SPS, pic_width_in_mbs_minus1 = 2^20 (ue), no cropping
        val bits = StringBuilder("01000010" + "11000000" + "00011110" + "1" + "1" + "1" + "1")
        bits.append("1").append("0") // max_num_ref_frames = 0, gaps = 0
        bits.append("0".repeat(20)).append("1").append("0".repeat(20)) // pic_width_in_mbs_minus1 = 2^20 - 1
        bits.append("1").append("1").append("1").append("0")
        while (bits.length % 8 != 0) bits.append('0')
        val sps = byteArrayOf(0x67) + ByteArray(bits.length / 8) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
        assertNull(SpsParser.parse(sps))
    }

    @Test
    fun `oversized PES is dropped, the stream continues`() {
        val data = Fixtures.bytes("opus.ts").copyOf()
        val pid = 0x41
        fun pidOf(i: Int) = ((data[i + 1].toInt() and 0x1F) shl 8) or (data[i + 2].toInt() and 0xFF)
        // the first video packet (index 2) starts a PES; make its length 0 so it keeps growing
        val first = 188 * 2
        check(pidOf(first) == pid)
        val afc = (data[first + 3].toInt() shr 4) and 3
        val off = if (afc and 2 != 0) first + 5 + (data[first + 4].toInt() and 0xFF) else first + 4
        data[off + 4] = 0
        data[off + 5] = 0
        val next = (first + 188 until data.size step 188).first { pidOf(it) == pid }
        val ccFirst = data[first + 3].toInt() and 0x0F
        val ccNext = data[next + 3].toInt() and 0x0F

        val c = Fixtures.Collect()
        val d = TsDemuxer(c)
        d.feed(data, 0, first + 188)
        val cont = ByteArray(188) { 0x55 }
        cont[0] = 0x47
        cont[1] = (pid shr 8).toByte()
        cont[2] = pid.toByte()
        // > 4 MiB of continuation, ending so that the fixture's next video packet is in sequence
        var n = 25_000
        while ((ccFirst + n + 1) and 0x0F != ccNext) n++
        var cc = ccFirst
        repeat(n) {
            cc = (cc + 1) and 0x0F
            cont[3] = (0x10 or cc).toByte()
            d.feed(cont)
        }
        d.feed(data, next, data.size - next)
        assertTrue(c.discontinuities.isEmpty(), "the flood itself was in sequence")
        assertTrue(c.pes.none { it.data.size > 1_000_000 }, "the oversized PES is never emitted")
        assertTrue(c.pes.count { it.kind == EsKind.H264 } >= 10, "later video still comes out")
    }
}
