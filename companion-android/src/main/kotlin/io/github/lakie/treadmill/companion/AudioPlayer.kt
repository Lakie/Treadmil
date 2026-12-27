package io.github.lakie.treadmill.companion

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import io.github.lakie.treadmill.companion.core.AudioClock
import io.github.lakie.treadmill.companion.core.AudioFormat
import io.github.lakie.treadmill.companion.core.AudioFrame
import io.github.lakie.treadmill.companion.core.AvSync
import java.nio.ByteBuffer
import android.media.AudioFormat as AndroidAudioFormat

/**
 * Opus / AAC -> MediaCodec -> AudioTrack (STREAM_MUSIC: console speakers or a BT device paired
 * with the R804, Android picks the route). Feeds the audio clock to [AvSync] so the picture waits
 * for the sound. Plays only while [enabled] (audio route "console" confirmed by the Pi).
 */
internal class AudioPlayer(private val sync: AvSync, private val maxBufferedUs: Long) {
    private val lock = Any()
    private var format: AudioFormat? = null
    private var codec: MediaCodec? = null
    private var output: Thread? = null

    @Volatile
    private var outputRunning = false

    @Volatile
    var enabled: Boolean = false
        set(value) {
            field = value
            if (!value) sync.clearAudioClock()
        }

    @Volatile
    var bufferedMs: Long = 0
        private set

    fun configure(f: AudioFormat) {
        synchronized(lock) {
            stopLocked()
            format = f
            startLocked()
        }
    }

    fun queue(frame: AudioFrame) {
        synchronized(lock) {
            if (codec == null && format != null) startLocked() // retry after a failed start (rate-limited)
            val c = codec ?: return
            try {
                val index = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (index < 0) return // decoder behind: drop this frame rather than add latency
                val buf = c.getInputBuffer(index) ?: return
                if (frame.data.size > buf.capacity()) {
                    c.queueInputBuffer(index, 0, 0, frame.ptsUs, 0)
                    return
                }
                buf.clear()
                buf.put(frame.data)
                c.queueInputBuffer(index, 0, frame.data.size, frame.ptsUs, 0)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "audio decoder input failed", e)
                stopLocked()
            }
        }
    }

    fun release() {
        synchronized(lock) {
            stopLocked()
            format = null
        }
    }

    private var failures = 0
    private var nextAttemptAt = 0L

    private fun startLocked() {
        val f = format ?: return
        if (SystemClock.uptimeMillis() < nextAttemptAt) return
        var c: MediaCodec? = null
        try {
            val mf = MediaFormat.createAudioFormat(f.mime, f.sampleRate, f.channels)
            f.csd.forEachIndexed { i, csd -> mf.setByteBuffer("csd-$i", ByteBuffer.wrap(csd)) }
            if (f.mime == AudioFormat.MIME_AAC) mf.setInteger(MediaFormat.KEY_IS_ADTS, 0)
            val created = MediaCodec.createDecoderByType(f.mime)
            c = created
            created.configure(mf, null, null, 0)
            created.start()
            codec = created
            failures = 0
            outputRunning = true
            output = Thread({ drain(created, f) }, "companion-audio-out").also { it.start() }
        } catch (e: Exception) {
            Log.e(TAG, "cannot start ${f.mime} decoder", e)
            if (codec == null) c?.release()
            stopLocked()
            if (++failures >= 3) nextAttemptAt = SystemClock.uptimeMillis() + 10_000L
        }
    }

    private fun stopLocked() {
        outputRunning = false
        output?.let {
            it.interrupt()
            try {
                it.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        output = null
        codec?.let {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
            }
            it.release()
        }
        codec = null
        sync.clearAudioClock()
    }

    private fun drain(c: MediaCodec, f: AudioFormat) {
        val info = MediaCodec.BufferInfo()
        var rate = f.sampleRate
        var channels = f.channels
        var track: AudioTrack? = null
        var clock = AudioClock(rate)
        val ts = AudioTimestamp()
        var lastClockAt = 0L
        try {
            while (outputRunning) {
                val index = try {
                    c.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                } catch (_: IllegalStateException) {
                    return
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = c.outputFormat
                    rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    track?.release()
                    track = null
                    continue
                }
                if (index < 0) continue
                val pcm = c.getOutputBuffer(index)
                if (!enabled || pcm == null || info.size == 0) {
                    c.releaseOutputBuffer(index, false)
                    val old = track
                    if (!enabled && old != null) {
                        old.pause()
                        old.flush()
                        old.release()
                        track = null
                        bufferedMs = 0
                    }
                    continue
                }
                var t = track
                if (t == null) {
                    t = createTrack(rate, channels)
                    if (t == null) {
                        c.releaseOutputBuffer(index, false)
                        continue
                    }
                    track = t
                    clock = AudioClock(rate)
                    t.play()
                }
                val frames = info.size / (2 * channels)
                val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                val buffered = clock.bufferedUs(played)
                bufferedMs = buffered / 1000
                if (buffered > maxBufferedUs) {
                    c.releaseOutputBuffer(index, false) // catch up: skip this chunk
                    continue
                }
                val bytes = ByteArray(info.size)
                pcm.position(info.offset)
                pcm.get(bytes, 0, info.size)
                c.releaseOutputBuffer(index, false)
                clock.onWrite(info.presentationTimeUs, frames)
                t.write(bytes, 0, bytes.size)

                val now = System.nanoTime()
                if (now - lastClockAt > CLOCK_PERIOD_NS && t.getTimestamp(ts)) {
                    lastClockAt = now
                    clock.ptsAtFrame(ts.framePosition)?.let { sync.onAudioClock(it, ts.nanoTime) }
                }
            }
        } finally {
            track?.release()
            bufferedMs = 0
            sync.clearAudioClock()
        }
    }

    private fun createTrack(rate: Int, channels: Int): AudioTrack? {
        val mask = if (channels == 1) AndroidAudioFormat.CHANNEL_OUT_MONO else AndroidAudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AndroidAudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        // Small buffer = low latency; at least 60 ms so the old RK3368 audio HAL does not underrun.
        val size = maxOf(min, rate * channels * 2 * 60 / 1000)
        return try {
            AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
                AndroidAudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                    .build(),
                size,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "cannot create AudioTrack", e)
            null
        }
    }

    private companion object {
        const val TAG = "CompanionAudio"
        const val INPUT_TIMEOUT_US = 5_000L
        const val OUTPUT_TIMEOUT_US = 10_000L
        const val CLOCK_PERIOD_NS = 100_000_000L
    }
}
