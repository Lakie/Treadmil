package io.github.lakie.treadmill.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class H264Test {
    @Test
    fun `SPS sizes - baseline without cropping, high with 1080p cropping`() {
        val qcif = SpsParser.parse(Fixtures.hex("6742c00b8c8d41626403c2211a80"))!!
        assertEquals(176 to 144, qcif.width to qcif.height)
        assertEquals(66, qcif.profileIdc)
        val hd = SpsParser.parse(Fixtures.hex("6764001facd9405005bb016a02020280000003008000001e478c18cb"))!!
        assertEquals(1280 to 720, hd.width to hd.height)
        assertEquals(100, hd.profileIdc)
        val fhd = SpsParser.parse(Fixtures.hex("67640028acd940780227e5c05a808080a0000003002000000791e30632c0"))!!
        assertEquals(1920 to 1080, fhd.width to fhd.height)
    }

    @Test
    fun `SPS rejects garbage`() {
        assertNull(SpsParser.parse(byteArrayOf()))
        assertNull(SpsParser.parse(Fixtures.hex("68ce3c80"))) // PPS, not SPS
        assertNull(SpsParser.parse(Fixtures.hex("6742")))
    }

    @Test
    fun `emulation prevention bytes are removed`() {
        assertTrue(SpsParser.unescape(Fixtures.hex("67000003010000030000"), 1).contentEquals(Fixtures.hex("0000010000000000").copyOfRange(0, 7)))
    }

    @Test
    fun `NAL split with 3- and 4-byte start codes`() {
        val au = Fixtures.hex("00000001" + "6742c00b" + "000001" + "68ce3c80" + "00000001" + "65888400")
        val nals = AnnexB.nalUnits(au)
        assertEquals(listOf(7, 8, 5), nals.map { it.type })
        assertEquals(listOf(4, 4, 4), nals.map { it.length })
        assertTrue(AnnexB.withStartCode(au, nals[1]).contentEquals(Fixtures.hex("0000000168ce3c80")))
    }

    @Test
    fun `gate drops until SPS+PPS+IDR, then feeds, reconfigures only on change`() {
        val gate = VideoGate()
        val sps = "00000001" + "6742c00b8c8d41626403c2211a80"
        val pps = "00000001" + "68ce3c80"
        val idr = "00000001" + "65888400"
        val p = "00000001" + "419a0000"
        assertSame(VideoGate.Result.Drop, gate.accept(Fixtures.hex(p)))
        assertSame(VideoGate.Result.Drop, gate.accept(Fixtures.hex(idr))) // IDR without parameter sets, no config yet
        val first = gate.accept(Fixtures.hex(sps + pps + idr))
        assertIs<VideoGate.Result.Configure>(first)
        assertEquals(176, first.config.width)
        assertSame(VideoGate.Result.Feed, gate.accept(Fixtures.hex(p)))
        assertSame(VideoGate.Result.Feed, gate.accept(Fixtures.hex(sps + pps + idr))) // same config
        gate.onDiscontinuity()
        assertSame(VideoGate.Result.Drop, gate.accept(Fixtures.hex(p)))
        assertSame(VideoGate.Result.Feed, gate.accept(Fixtures.hex(idr))) // known config, IDR resyncs
        val hd = "00000001" + "6764001facd9405005bb016a02020280000003008000001e478c18cb"
        val second = gate.accept(Fixtures.hex(hd + pps + idr))
        assertIs<VideoGate.Result.Configure>(second)
        assertEquals(1280, second.config.width)
    }
}
