package io.github.lakie.treadmill.companion.core

/** Elementary streams the companion sends (companion/PROTOCOL.md §1). */
public enum class EsKind { H264, AAC_ADTS, OPUS }

/** One complete PES: an access unit (video) or one or more audio frames. */
public class PesPacket(
    public val kind: EsKind,
    public val pid: Int,
    /** 33-bit PTS in 90 kHz units, as in the stream (not unwrapped), or null if absent. */
    public val pts90k: Long?,
    public val data: ByteArray,
)

public interface TsListener {
    public fun onPes(pes: PesPacket)

    /** Packets were lost or the byte stream lost sync: the current PES of [pid] was dropped. */
    public fun onDiscontinuity(pid: Int) {}

    /** A (new) program map: PID -> stream kind, only the kinds we understand. */
    public fun onProgram(streams: Map<Int, EsKind>) {}
}

/**
 * Streaming MPEG-TS demultiplexer for one program (what `mpegtsmux` produces).
 *
 * Feed it arbitrary chunks of the TCP byte stream. A PES with a known length is emitted as soon
 * as it is complete (`mpegtsmux` writes the length whenever it fits in 16 bits, i.e. every audio
 * frame and video frames < 64 KiB); a PES with length 0 (large IDR) is emitted when the next starts.
 */
public class TsDemuxer(private val listener: TsListener) {
    private val carry = ByteArray(PACKET_SIZE)
    private var carryLen = 0
    private var pmtPid = -1
    private var streams: Map<Int, EsKind> = emptyMap()
    private val lastCc = HashMap<Int, Int>()
    private val pes = HashMap<Int, PesAssembler>()

    /** Bytes skipped to regain the 0x47 sync (diagnostics). */
    public var syncLossBytes: Long = 0
        private set

    public fun reset() {
        carryLen = 0
        pmtPid = -1
        streams = emptyMap()
        lastCc.clear()
        pes.clear()
    }

    public fun feed(buf: ByteArray, off: Int = 0, len: Int = buf.size - off) {
        require(off >= 0 && len >= 0 && off + len <= buf.size)
        var pos = off
        val end = off + len
        if (carryLen > 0) {
            val take = minOf(PACKET_SIZE - carryLen, end - pos)
            System.arraycopy(buf, pos, carry, carryLen, take)
            carryLen += take
            pos += take
            if (carryLen < PACKET_SIZE) return
            carryLen = 0
            if (carry[0] == SYNC) {
                packet(carry, 0)
            } else {
                // Lost sync inside the carried bytes: rescan them together with the rest.
                lostSync(1)
                val rest = carry.copyOfRange(1, PACKET_SIZE)
                feed(rest)
            }
        }
        while (pos < end) {
            // A packet is trusted only if the next one (when already here) also starts with 0x47,
            // so a stray 0x47 inside garbage or a shifted packet is not taken for a packet start.
            if (buf[pos] != SYNC || (end - pos > PACKET_SIZE && buf[pos + PACKET_SIZE] != SYNC)) {
                val start = pos
                pos++
                while (pos < end && buf[pos] != SYNC) pos++
                lostSync(pos - start)
                continue
            }
            if (end - pos < PACKET_SIZE) {
                System.arraycopy(buf, pos, carry, 0, end - pos)
                carryLen = end - pos
                return
            }
            packet(buf, pos)
            pos += PACKET_SIZE
        }
    }

    /** Emit any pending PES (e.g. at end of a file). */
    public fun flush() {
        for ((pid, a) in pes) a.finish(pid)?.let(listener::onPes)
    }

    private fun lostSync(bytes: Int) {
        syncLossBytes += bytes
        // Without sync, continuity is unknown for every PID: report a gap on all streams.
        pes.clear()
        lastCc.clear()
        for (pid in streams.keys) listener.onDiscontinuity(pid)
    }

    private fun dropPes(pid: Int) {
        val had = pes.remove(pid) != null
        if (had || streams.containsKey(pid)) listener.onDiscontinuity(pid)
    }

    private fun packet(b: ByteArray, p: Int) {
        val b1 = b[p + 1].toInt() and 0xFF
        if (b1 and 0x80 != 0) { // transport_error_indicator
            val pid = ((b1 and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
            dropPes(pid)
            return
        }
        val pusi = b1 and 0x40 != 0
        val pid = ((b1 and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        val b3 = b[p + 3].toInt() and 0xFF
        val afc = (b3 shr 4) and 3
        val cc = b3 and 0x0F
        var payload = p + 4
        var discontinuityFlag = false
        if (afc and 2 != 0) {
            val afLen = b[p + 4].toInt() and 0xFF
            if (afLen > 0) discontinuityFlag = (b[p + 5].toInt() and 0x80) != 0
            payload += 1 + afLen
        }
        val hasPayload = afc and 1 != 0
        val pktEnd = p + PACKET_SIZE
        if (!hasPayload || payload >= pktEnd) return // afLen may eat the whole packet
        if (pid == NULL_PID) return

        val last = lastCc[pid]
        if (last != null && !discontinuityFlag) {
            if (cc == last) return // duplicate packet, allowed once
            if (cc != ((last + 1) and 0x0F)) dropPes(pid)
        }
        lastCc[pid] = cc

        when {
            pid == PAT_PID -> if (pusi) parsePat(b, payload, pktEnd)
            pid == pmtPid -> if (pusi) parsePmt(b, payload, pktEnd)
            else -> {
                val kind = streams[pid] ?: return
                if (pusi) {
                    pes[pid]?.finish(pid)?.let(listener::onPes)
                    pes[pid] = PesAssembler(kind)
                }
                val a = pes[pid] ?: return // joined mid-PES: wait for the next start
                a.append(b, payload, pktEnd - payload)
                if (a.complete()) {
                    pes.remove(pid)
                    a.finish(pid)?.let(listener::onPes)
                }
            }
        }
    }

    /** Returns (start, end) of the section body after table header checks, or null. */
    private fun section(b: ByteArray, payload: Int, end: Int, tableId: Int): IntArray? {
        if (payload >= end) return null
        val ptr = payload + 1 + (b[payload].toInt() and 0xFF)
        if (ptr + 3 > end || (b[ptr].toInt() and 0xFF) != tableId) return null
        val len = ((b[ptr + 1].toInt() and 0x0F) shl 8) or (b[ptr + 2].toInt() and 0xFF)
        val secEnd = ptr + 3 + len
        if (len < 9 || secEnd > end) return null // sections spanning packets are not used by mpegtsmux
        if (Crc32Mpeg.compute(b, ptr, secEnd - ptr) != 0) return null
        return intArrayOf(ptr + 8, secEnd - 4)
    }

    private fun parsePat(b: ByteArray, payload: Int, end: Int) {
        val (start, stop) = section(b, payload, end, 0x00) ?: return
        var i = start
        while (i + 4 <= stop) {
            val program = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            val pid = ((b[i + 2].toInt() and 0x1F) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (program != 0) {
                pmtPid = pid
                return
            }
            i += 4
        }
    }

    private fun parsePmt(b: ByteArray, payload: Int, end: Int) {
        val (start, stop) = section(b, payload, end, 0x02) ?: return
        if (start + 4 > stop) return
        val progInfoLen = ((b[start + 2].toInt() and 0x0F) shl 8) or (b[start + 3].toInt() and 0xFF)
        var i = start + 4 + progInfoLen
        val found = LinkedHashMap<Int, EsKind>()
        while (i + 5 <= stop) {
            val type = b[i].toInt() and 0xFF
            val pid = ((b[i + 1].toInt() and 0x1F) shl 8) or (b[i + 2].toInt() and 0xFF)
            val infoLen = ((b[i + 3].toInt() and 0x0F) shl 8) or (b[i + 4].toInt() and 0xFF)
            val infoStart = i + 5
            val infoEnd = minOf(infoStart + infoLen, stop)
            val kind = when (type) {
                0x1B -> EsKind.H264
                0x0F -> EsKind.AAC_ADTS
                0x06 -> if (hasOpusRegistration(b, infoStart, infoEnd)) EsKind.OPUS else null
                else -> null
            }
            if (kind != null && found.size < MAX_STREAMS) found[pid] = kind
            i = infoEnd
        }
        if (found != streams) {
            streams = found
            pes.keys.retainAll(found.keys)
            listener.onProgram(found)
        }
    }

    private fun hasOpusRegistration(b: ByteArray, start: Int, end: Int): Boolean {
        var i = start
        while (i + 2 <= end) {
            val tag = b[i].toInt() and 0xFF
            val len = b[i + 1].toInt() and 0xFF
            if (tag == 0x05 && len >= 4 && i + 6 <= end &&
                b[i + 2] == 'O'.code.toByte() && b[i + 3] == 'p'.code.toByte() &&
                b[i + 4] == 'u'.code.toByte() && b[i + 5] == 's'.code.toByte()
            ) return true
            i += 2 + len
        }
        return false
    }

    private class PesAssembler(val kind: EsKind) {
        private var buf = ByteArray(4096)
        private var len = 0

        /** Grew past [MAX_PES]: garbage, never emitted. */
        private var corrupt = false

        fun append(src: ByteArray, off: Int, n: Int) {
            if (corrupt) return
            if (len + n > MAX_PES) {
                corrupt = true
                buf = ByteArray(0)
                len = 0
                return
            }
            if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
            System.arraycopy(src, off, buf, len, n)
            len += n
        }

        private fun declaredLength(): Int =
            if (len < 6) -1 else ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)

        fun complete(): Boolean {
            val declared = declaredLength()
            return declared > 0 && len >= 6 + declared
        }

        fun finish(pid: Int): PesPacket? {
            if (corrupt || len < 9 || buf[0].toInt() != 0 || buf[1].toInt() != 0 || buf[2].toInt() != 1) return null
            val flags = (buf[7].toInt() and 0xFF) shr 6
            val hdrLen = buf[8].toInt() and 0xFF
            val dataStart = 9 + hdrLen
            val declared = declaredLength()
            val dataEnd = if (declared > 0) minOf(len, 6 + declared) else len
            if (dataStart > dataEnd) return null
            val pts = if (flags and 2 != 0 && hdrLen >= 5) readTimestamp(buf, 9) else null
            return PesPacket(kind, pid, pts, buf.copyOfRange(dataStart, dataEnd))
        }
    }

    public companion object {
        public const val PACKET_SIZE: Int = 188
        private const val SYNC: Byte = 0x47
        private const val PAT_PID = 0
        private const val NULL_PID = 0x1FFF
        private const val MAX_PES = 4 * 1024 * 1024
        private const val MAX_STREAMS = 8

        internal fun readTimestamp(b: ByteArray, p: Int): Long =
            (((b[p].toLong() and 0x0E) shl 29) or
                ((b[p + 1].toLong() and 0xFF) shl 22) or
                ((b[p + 2].toLong() and 0xFE) shl 14) or
                ((b[p + 3].toLong() and 0xFF) shl 7) or
                ((b[p + 4].toLong() and 0xFE) shr 1))
    }
}

/** CRC-32/MPEG-2 (poly 0x04C11DB7, no reflection, init 0xFFFFFFFF). Over a section incl. its CRC = 0. */
internal object Crc32Mpeg {
    private val table = IntArray(256) { n ->
        var c = n shl 24
        repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
        c
    }

    fun compute(b: ByteArray, off: Int, len: Int): Int {
        var crc = -1
        for (i in off until off + len) {
            crc = (crc shl 8) xor table[((crc ushr 24) xor (b[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }
}
