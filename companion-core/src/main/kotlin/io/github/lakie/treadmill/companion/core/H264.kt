package io.github.lakie.treadmill.companion.core

/** NAL unit inside an Annex B buffer: [offset] points at the NAL header byte (after the start code). */
public class NalUnit(public val type: Int, public val offset: Int, public val length: Int)

public object AnnexB {
    public const val NAL_IDR: Int = 5
    public const val NAL_SPS: Int = 7
    public const val NAL_PPS: Int = 8

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    public fun nalUnits(data: ByteArray): List<NalUnit> {
        val out = ArrayList<NalUnit>()
        var i = 0
        var start = -1
        val n = data.size
        while (i + 2 < n) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                if (start >= 0) {
                    var end = i
                    if (end > start && data[end - 1].toInt() == 0) end-- // 4-byte start code
                    if (end > start) out += NalUnit(data[start].toInt() and 0x1F, start, end - start)
                }
                i += 3
                start = i
            } else {
                i++
            }
        }
        if (start in 0 until n) out += NalUnit(data[start].toInt() and 0x1F, start, n - start)
        return out
    }

    /** NAL payload with a 4-byte start code, the form MediaCodec accepts for csd-0 / csd-1. */
    public fun withStartCode(data: ByteArray, nal: NalUnit): ByteArray =
        START_CODE + data.copyOfRange(nal.offset, nal.offset + nal.length)
}

/** Decoder configuration taken from an access unit that carries SPS + PPS (+ IDR). */
public class H264Config(
    public val sps: ByteArray,
    public val pps: ByteArray,
    public val width: Int,
    public val height: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is H264Config && sps.contentEquals(other.sps) && pps.contentEquals(other.pps)

    override fun hashCode(): Int = sps.contentHashCode() * 31 + pps.contentHashCode()

    override fun toString(): String = "H264Config(${width}x$height)"
}

public class SpsInfo(public val profileIdc: Int, public val levelIdc: Int, public val width: Int, public val height: Int)

/** Minimal SPS parser: profile, level and the cropped picture size (ITU-T H.264 §7.3.2.1.1). */
public object SpsParser {
    /** Largest picture the console's decoder is asked to handle (RK3368: 1080p). */
    public const val MAX_WIDTH: Int = 1920
    public const val MAX_HEIGHT: Int = 1088

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /** [nal] starts with the NAL header byte (type 7). Returns null if it is not a valid SPS. */
    public fun parse(nal: ByteArray): SpsInfo? = try {
        parseOrThrow(nal)
    } catch (_: IndexOutOfBoundsException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    private fun parseOrThrow(nal: ByteArray): SpsInfo? {
        if (nal.isEmpty() || (nal[0].toInt() and 0x1F) != AnnexB.NAL_SPS) return null
        val r = BitReader(unescape(nal, 1))
        val profile = r.bits(8)
        r.bits(8) // constraint flags
        val level = r.bits(8)
        r.ue() // seq_parameter_set_id
        var chromaFormat = 1
        var separateColourPlane = false
        if (profile in HIGH_PROFILES) {
            chromaFormat = r.ue()
            if (chromaFormat == 3) separateColourPlane = r.bit()
            r.ue() // bit_depth_luma_minus8
            r.ue() // bit_depth_chroma_minus8
            r.bit() // qpprime_y_zero_transform_bypass_flag
            if (r.bit()) { // seq_scaling_matrix_present_flag
                val lists = if (chromaFormat != 3) 8 else 12
                for (i in 0 until lists) if (r.bit()) skipScalingList(r, if (i < 6) 16 else 64)
            }
        }
        r.ue() // log2_max_frame_num_minus4
        when (r.ue()) { // pic_order_cnt_type
            0 -> r.ue()
            1 -> {
                r.bit()
                r.se()
                r.se()
                repeat(r.ue()) { r.se() }
            }
        }
        r.ue() // max_num_ref_frames
        r.bit() // gaps_in_frame_num_value_allowed_flag
        val widthMbs = r.ue() + 1
        val heightMapUnits = r.ue() + 1
        val frameMbsOnly = r.bit()
        if (!frameMbsOnly) r.bit()
        r.bit() // direct_8x8_inference_flag
        var cropL = 0
        var cropR = 0
        var cropT = 0
        var cropB = 0
        if (r.bit()) {
            cropL = r.ue()
            cropR = r.ue()
            cropT = r.ue()
            cropB = r.ue()
        }
        val heightFactor = if (frameMbsOnly) 1 else 2
        val arrayType = if (separateColourPlane) 0 else chromaFormat
        val (cropUnitX, cropUnitY) = if (arrayType == 0) {
            1 to heightFactor
        } else {
            val subW = if (chromaFormat == 3) 1 else 2
            val subH = if (chromaFormat == 1) 2 else 1
            subW to subH * heightFactor
        }
        // Long arithmetic: ue() values from a hostile stream can be up to 2^31.
        val width = widthMbs.toLong() * 16 - cropUnitX.toLong() * (cropL.toLong() + cropR)
        val height = heightFactor.toLong() * heightMapUnits * 16 - cropUnitY.toLong() * (cropT.toLong() + cropB)
        if (width <= 0 || height <= 0 || width > MAX_WIDTH || height > MAX_HEIGHT) return null
        return SpsInfo(profile, level, width.toInt(), height.toInt())
    }

    private fun skipScalingList(r: BitReader, size: Int) {
        var last = 8
        var next = 8
        for (j in 0 until size) {
            if (next != 0) next = (last + r.se() + 256) % 256
            if (next != 0) last = next
        }
    }

    /** Remove emulation prevention bytes (00 00 03 -> 00 00). */
    internal fun unescape(src: ByteArray, from: Int): ByteArray {
        val out = ByteArray(src.size - from)
        var n = 0
        var zeros = 0
        for (i in from until src.size) {
            val b = src[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out[n++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.copyOf(n)
    }

    private class BitReader(private val d: ByteArray) {
        private var pos = 0

        fun bit(): Boolean {
            val byte = d[pos ushr 3].toInt()
            val v = (byte shr (7 - (pos and 7))) and 1
            pos++
            return v == 1
        }

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or (if (bit()) 1 else 0) }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (!bit()) {
                zeros++
                check(zeros <= 31) { "bad exp-golomb" }
            }
            return ((1L shl zeros) - 1 + bits(zeros)).toInt()
        }

        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }
    }
}

/**
 * Lets video through to the decoder only from a decodable point on: an access unit with
 * SPS + PPS + IDR. After a discontinuity it waits for the next such point again.
 */
public class VideoGate {
    public sealed class Result {
        public object Drop : Result()

        public object Feed : Result()

        /** (Re)configure the decoder with [config], then feed this access unit. */
        public class Configure(public val config: H264Config) : Result()
    }

    public var config: H264Config? = null
        private set
    private var synced = false

    public val isSynced: Boolean get() = synced

    public fun onDiscontinuity() {
        synced = false
    }

    /** Forget the configuration too (new decoder / new connection). */
    public fun reset() {
        synced = false
        config = null
    }

    public fun accept(au: ByteArray): Result {
        val nals = AnnexB.nalUnits(au)
        val idr = nals.any { it.type == AnnexB.NAL_IDR }
        if (synced && !idr) return Result.Feed
        val spsNal = nals.firstOrNull { it.type == AnnexB.NAL_SPS }
        val ppsNal = nals.firstOrNull { it.type == AnnexB.NAL_PPS }
        if (spsNal == null || ppsNal == null) {
            // An IDR without parameter sets is fine once we already have a matching config.
            return if (synced || (idr && config != null)) {
                synced = true
                Result.Feed
            } else {
                Result.Drop
            }
        }
        if (!idr && !synced) return Result.Drop
        val sps = AnnexB.withStartCode(au, spsNal)
        val pps = AnnexB.withStartCode(au, ppsNal)
        val info = SpsParser.parse(au.copyOfRange(spsNal.offset, spsNal.offset + spsNal.length)) ?: return Result.Drop
        val newConfig = H264Config(sps, pps, info.width, info.height)
        synced = true
        return if (newConfig != config) {
            config = newConfig
            Result.Configure(newConfig)
        } else {
            Result.Feed
        }
    }
}
