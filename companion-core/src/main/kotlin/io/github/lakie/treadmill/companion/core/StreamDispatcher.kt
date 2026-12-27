package io.github.lakie.treadmill.companion.core

/** What the Android decoders get from the byte stream. */
public interface StreamSink {
    /** (Re)create the video decoder for [config] before the next [onVideo]. */
    public fun onVideoConfig(config: H264Config)

    /** One access unit (Annex B), decodable given the last config. */
    public fun onVideo(au: ByteArray, ptsUs: Long, keyFrame: Boolean)

    /** (Re)create the audio decoder; [AudioFormat.csd] is the codec-specific data for MediaCodec. */
    public fun onAudioConfig(format: AudioFormat)

    public fun onAudio(frame: AudioFrame)
}

public class AudioFormat(
    /** MediaCodec MIME type: "audio/opus" or "audio/mp4a-latm". */
    public val mime: String,
    public val sampleRate: Int,
    public val channels: Int,
    public val csd: List<ByteArray>,
) {
    override fun equals(other: Any?): Boolean =
        other is AudioFormat && mime == other.mime && sampleRate == other.sampleRate &&
            channels == other.channels && csd.size == other.csd.size &&
            csd.indices.all { csd[it].contentEquals(other.csd[it]) }

    override fun hashCode(): Int = (mime.hashCode() * 31 + sampleRate) * 31 + channels

    override fun toString(): String = "AudioFormat($mime, $sampleRate Hz, $channels ch)"

    public companion object {
        public const val MIME_OPUS: String = "audio/opus"
        public const val MIME_AAC: String = "audio/mp4a-latm"

        public fun opus(channels: Int = 2): AudioFormat = AudioFormat(
            MIME_OPUS, OpusInTs.SAMPLE_RATE, channels,
            listOf(
                OpusInTs.opusHead(channels),
                OpusInTs.csdNanos(OpusInTs.preSkipNanos()),
                OpusInTs.csdNanos(OpusInTs.SEEK_PREROLL_NANOS),
            ),
        )
    }
}

/**
 * Glue between [TsDemuxer] and the decoders: keyframe gating, PTS unwrapping on one shared
 * timeline, splitting audio PES into frames, decoder (re)configuration.
 */
public class StreamDispatcher(private val sink: StreamSink) : TsListener {
    private val demuxer = TsDemuxer(this)
    private val gate = VideoGate()
    private val pts = PtsUnwrapper()
    private var videoPid = -1
    private var audioFormat: AudioFormat? = null

    public var droppedVideoUnits: Long = 0
        private set
    public var discontinuities: Long = 0
        private set

    public fun feed(buf: ByteArray, off: Int, len: Int) {
        demuxer.feed(buf, off, len)
    }

    /** New connection: everything starts over, decoders get reconfigured. */
    public fun reset() {
        demuxer.reset()
        gate.reset()
        pts.reset()
        videoPid = -1
        audioFormat = null
    }

    /**
     * The decoder could not take an access unit (input full, codec restarted): drop video until
     * the next IDR so it never decodes P-frames with a missing reference.
     */
    public fun requestVideoResync() {
        gate.onDiscontinuity()
    }

    override fun onProgram(streams: Map<Int, EsKind>) {
        videoPid = streams.entries.firstOrNull { it.value == EsKind.H264 }?.key ?: -1
    }

    override fun onDiscontinuity(pid: Int) {
        discontinuities++
        if (pid == videoPid) gate.onDiscontinuity()
    }

    override fun onPes(pes: PesPacket) {
        val raw = pes.pts90k ?: return // mpegtsmux always writes PTS; without it we cannot sync
        val ptsUs = pts.toMicros(raw)
        when (pes.kind) {
            EsKind.H264 -> when (val r = gate.accept(pes.data)) {
                VideoGate.Result.Drop -> droppedVideoUnits++
                VideoGate.Result.Feed -> sink.onVideo(pes.data, ptsUs, AnnexB.nalUnits(pes.data).any { it.type == AnnexB.NAL_IDR })
                is VideoGate.Result.Configure -> {
                    sink.onVideoConfig(r.config)
                    sink.onVideo(pes.data, ptsUs, true)
                }
            }
            EsKind.OPUS -> {
                ensureAudio(AudioFormat.opus())
                var t = ptsUs
                for (packet in OpusInTs.packets(pes.data)) {
                    val d = OpusInTs.packetDurationUs(packet)
                    sink.onAudio(AudioFrame(packet, t, d))
                    t += d
                }
            }
            EsKind.AAC_ADTS -> {
                var t = ptsUs
                for ((header, frame) in Adts.frames(pes.data)) {
                    val channels = if (header.channelConfig in 1..2) header.channelConfig else 2
                    ensureAudio(AudioFormat(AudioFormat.MIME_AAC, header.sampleRate, channels, listOf(header.audioSpecificConfig())))
                    sink.onAudio(AudioFrame(frame, t, header.durationUs))
                    t += header.durationUs
                }
            }
        }
    }

    private fun ensureAudio(format: AudioFormat) {
        if (format != audioFormat) {
            audioFormat = format
            sink.onAudioConfig(format)
        }
    }
}
