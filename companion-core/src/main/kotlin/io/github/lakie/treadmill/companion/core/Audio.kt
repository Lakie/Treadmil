package io.github.lakie.treadmill.companion.core

/** One encoded audio frame with its presentation time in microseconds (unwrapped). */
public class AudioFrame(public val data: ByteArray, public val ptsUs: Long, public val durationUs: Long)

/** Opus in MPEG-TS (ETSI TS 102 366 style control header used by GStreamer / FFmpeg). */
public object OpusInTs {
    public const val SAMPLE_RATE: Int = 48_000

    /** Splits a PES payload into raw Opus packets. Malformed tails are dropped. */
    public fun packets(payload: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i + 2 <= payload.size) {
            val prefix = ((payload[i].toInt() and 0xFF) shl 3) or ((payload[i + 1].toInt() and 0xFF) ushr 5)
            if (prefix != 0x3FF) break
            val flags = payload[i + 1].toInt() and 0xFF
            val startTrim = flags and 0x10 != 0
            val endTrim = flags and 0x08 != 0
            val controlExt = flags and 0x04 != 0
            i += 2
            var size = 0
            while (true) {
                if (i >= payload.size) return out
                val b = payload[i++].toInt() and 0xFF
                size += b
                if (b != 0xFF) break
            }
            if (startTrim) i += 2
            if (endTrim) i += 2
            if (controlExt) {
                if (i >= payload.size) return out
                i += 1 + (payload[i].toInt() and 0xFF)
            }
            if (size == 0 || i + size > payload.size) return out
            out += payload.copyOfRange(i, i + size)
            i += size
        }
        return out
    }

    /** Duration of one Opus packet in microseconds from its TOC byte (RFC 6716 §3.1). */
    public fun packetDurationUs(packet: ByteArray): Long {
        if (packet.isEmpty()) return 0
        val toc = packet[0].toInt() and 0xFF
        val config = toc ushr 3
        val frameUs = when {
            config < 12 -> intArrayOf(10_000, 20_000, 40_000, 60_000)[config and 3]
            config < 16 -> intArrayOf(10_000, 20_000)[config and 1]
            else -> intArrayOf(2_500, 5_000, 10_000, 20_000)[config and 3]
        }
        val frames = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 0
        }
        return frameUs.toLong() * frames
    }

    /** `OpusHead` identification header (RFC 7845 §5.1), csd-0 for MediaCodec "audio/opus". */
    public fun opusHead(channels: Int = 2, preSkip: Int = 312, inputSampleRate: Int = SAMPLE_RATE): ByteArray {
        require(channels in 1..2) { "mapping family 0 supports 1 or 2 channels" }
        val b = ByteArray(19)
        "OpusHead".forEachIndexed { i, c -> b[i] = c.code.toByte() }
        b[8] = 1
        b[9] = channels.toByte()
        putLe(b, 10, preSkip.toLong(), 2)
        putLe(b, 12, inputSampleRate.toLong(), 4)
        // output gain 0, channel mapping family 0
        return b
    }

    /** csd-1 (codec delay) / csd-2 (seek pre-roll) for MediaCodec: nanoseconds, 64-bit little-endian. */
    public fun csdNanos(nanos: Long): ByteArray = ByteArray(8).also { putLe(it, 0, nanos, 8) }

    public fun preSkipNanos(preSkip: Int = 312): Long = preSkip * 1_000_000_000L / SAMPLE_RATE

    public const val SEEK_PREROLL_NANOS: Long = 80_000_000L

    private fun putLe(b: ByteArray, off: Int, v: Long, n: Int) {
        for (k in 0 until n) b[off + k] = (v ushr (8 * k)).toByte()
    }
}

public class AdtsHeader(
    public val objectType: Int,
    public val sampleRateIndex: Int,
    public val channelConfig: Int,
    public val headerLength: Int,
    public val frameLength: Int,
) {
    public val sampleRate: Int get() = Adts.SAMPLE_RATES.getOrElse(sampleRateIndex) { 0 }

    /** AudioSpecificConfig (2 bytes), csd-0 for MediaCodec "audio/mp4a-latm". */
    public fun audioSpecificConfig(): ByteArray {
        val v = (objectType shl 11) or (sampleRateIndex shl 7) or (channelConfig shl 3)
        return byteArrayOf((v ushr 8).toByte(), v.toByte())
    }

    public val durationUs: Long get() = if (sampleRate == 0) 0 else 1024L * 1_000_000L / sampleRate
}

public object Adts {
    internal val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    public fun header(b: ByteArray, off: Int): AdtsHeader? {
        if (off + 7 > b.size) return null
        if ((b[off].toInt() and 0xFF) != 0xFF || (b[off + 1].toInt() and 0xF0) != 0xF0) return null
        val protectionAbsent = b[off + 1].toInt() and 1 == 1
        val profile = (b[off + 2].toInt() and 0xC0) ushr 6
        val sfIndex = (b[off + 2].toInt() and 0x3C) ushr 2
        val channels = ((b[off + 2].toInt() and 1) shl 2) or ((b[off + 3].toInt() and 0xC0) ushr 6)
        val frameLength = ((b[off + 3].toInt() and 0x03) shl 11) or
            ((b[off + 4].toInt() and 0xFF) shl 3) or ((b[off + 5].toInt() and 0xE0) ushr 5)
        val headerLength = if (protectionAbsent) 7 else 9
        if (sfIndex >= SAMPLE_RATES.size || frameLength < headerLength) return null
        return AdtsHeader(profile + 1, sfIndex, channels, headerLength, frameLength)
    }

    /** Splits a PES payload into (header, raw AAC frame without ADTS header). */
    public fun frames(payload: ByteArray): List<Pair<AdtsHeader, ByteArray>> {
        val out = ArrayList<Pair<AdtsHeader, ByteArray>>()
        var i = 0
        while (i < payload.size) {
            val h = header(payload, i) ?: break
            if (i + h.frameLength > payload.size) break
            out += h to payload.copyOfRange(i + h.headerLength, i + h.frameLength)
            i += h.frameLength
        }
        return out
    }
}

/** Unwraps 33-bit 90 kHz timestamps into a monotonic microsecond timeline. */
public class PtsUnwrapper {
    private var last: Long? = null

    public fun reset() {
        last = null
    }

    public fun unwrap(pts90k: Long): Long {
        val prev = last
        val ext = if (prev == null) {
            pts90k and MASK
        } else {
            var delta = (pts90k - prev) and MASK
            if (delta >= WRAP / 2) delta -= WRAP
            prev + delta
        }
        last = ext
        return ext
    }

    public fun toMicros(pts90k: Long): Long = unwrap(pts90k) * 100 / 9

    private companion object {
        const val WRAP = 1L shl 33
        const val MASK = WRAP - 1
    }
}
