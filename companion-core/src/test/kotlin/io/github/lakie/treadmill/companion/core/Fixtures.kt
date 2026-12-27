package io.github.lakie.treadmill.companion.core

/** Test streams in src/test/resources/ts, produced by GStreamer `mpegtsmux` (see README.md of the module). */
internal object Fixtures {
    fun bytes(name: String): ByteArray =
        checkNotNull(Fixtures::class.java.getResourceAsStream("/ts/$name")) { "missing fixture $name" }.use { it.readBytes() }

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    class Collect : TsListener {
        val pes = ArrayList<PesPacket>()
        val discontinuities = ArrayList<Int>()
        val programs = ArrayList<Map<Int, EsKind>>()

        override fun onPes(pes: PesPacket) {
            this.pes += pes
        }

        override fun onDiscontinuity(pid: Int) {
            discontinuities += pid
        }

        override fun onProgram(streams: Map<Int, EsKind>) {
            programs += streams
        }
    }

    class Sink : StreamSink {
        val configs = ArrayList<H264Config>()
        val video = ArrayList<Pair<Long, Boolean>>()
        val audioConfigs = ArrayList<AudioFormat>()
        val audio = ArrayList<AudioFrame>()

        override fun onVideoConfig(config: H264Config) {
            configs += config
        }

        override fun onVideo(au: ByteArray, ptsUs: Long, keyFrame: Boolean) {
            video += ptsUs to keyFrame
        }

        override fun onAudioConfig(format: AudioFormat) {
            audioConfigs += format
        }

        override fun onAudio(frame: AudioFrame) {
            audio += frame
        }
    }
}
