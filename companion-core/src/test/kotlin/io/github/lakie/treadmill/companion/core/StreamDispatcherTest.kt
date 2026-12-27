package io.github.lakie.treadmill.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamDispatcherTest {
    private fun run(name: String, chunk: Int = 1316): Fixtures.Sink {
        val sink = Fixtures.Sink()
        val d = StreamDispatcher(sink)
        val data = Fixtures.bytes(name)
        var i = 0
        while (i < data.size) {
            val n = minOf(chunk, data.size - i)
            d.feed(data, i, n)
            i += n
        }
        return sink
    }

    @Test
    fun `opus stream - one config, keyframe first, audio frames on the same timeline`() {
        val s = run("opus.ts")
        assertEquals(1, s.configs.size)
        assertEquals(176, s.configs[0].width)
        assertEquals(144, s.configs[0].height)
        assertTrue(s.video.first().second, "first fed AU must be a keyframe")
        assertEquals(20, s.video.size)
        assertEquals(3_600_000_000L, s.video.first().first) // 324000000 / 90 kHz in µs
        assertEquals(listOf(AudioFormat.opus()), s.audioConfigs)
        assertEquals(31, s.audio.size)
        assertTrue(s.audio.all { it.durationUs == 20_000L })
        assertEquals(3_600_000_000L, s.audio.first().ptsUs)
        val step = s.video[1].first - s.video[0].first
        assertTrue(step in 33_000..34_000, "video step $step")
    }

    @Test
    fun `aac stream - AudioSpecificConfig from ADTS`() {
        val s = run("aac.ts")
        val cfg = s.audioConfigs.single()
        assertEquals(AudioFormat.MIME_AAC, cfg.mime)
        assertEquals(48000, cfg.sampleRate)
        assertEquals(2, cfg.channels)
        assertEquals(30, s.audio.size)
    }

    @Test
    fun `joined mid-stream - video dropped until the first IDR`() {
        val sink = Fixtures.Sink()
        val d = StreamDispatcher(sink)
        val data = Fixtures.bytes("join-midstream.ts")
        d.feed(data, 0, data.size)
        assertTrue(d.droppedVideoUnits > 0, "the stream starts with P-frames")
        assertEquals(1, sink.configs.size)
        assertEquals(320, sink.configs[0].width)
        assertTrue(sink.video.first().second)
        assertTrue(sink.audio.isNotEmpty())
    }

    @Test
    fun `reset forgets the decoder config`() {
        val sink = Fixtures.Sink()
        val d = StreamDispatcher(sink)
        val data = Fixtures.bytes("opus.ts")
        d.feed(data, 0, data.size)
        d.reset()
        d.feed(data, 0, data.size)
        assertEquals(2, sink.configs.size)
        assertEquals(2, sink.audioConfigs.size)
    }

    @Test
    fun `resync request drops video until the next IDR`() {
        val sink = Fixtures.Sink()
        val d = StreamDispatcher(sink)
        val data = Fixtures.bytes("opus.ts")
        val half = 188 * 20
        d.feed(data, 0, half)
        val before = sink.video.size
        d.requestVideoResync()
        d.feed(data, half, data.size - half)
        val after = sink.video.drop(before)
        assertTrue(after.isNotEmpty())
        assertTrue(after.first().second, "after resync the first fed AU is a keyframe")
        assertTrue(d.droppedVideoUnits > 0)
        assertEquals(1, sink.configs.size)
    }
}
