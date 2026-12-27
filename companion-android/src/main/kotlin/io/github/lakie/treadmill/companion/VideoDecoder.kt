package io.github.lakie.treadmill.companion

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.lakie.treadmill.companion.core.AvSync
import io.github.lakie.treadmill.companion.core.H264Config
import io.github.lakie.treadmill.companion.core.RateMeter
import java.nio.ByteBuffer

/**
 * H.264 -> MediaCodec -> Surface. Input comes from the stream thread, output is drained on an
 * own thread and released at the time [AvSync] decides. Thread-safe: [setSurface] is called from
 * the UI thread (surfaceCreated / surfaceDestroyed).
 */
internal class VideoDecoder(private val sync: AvSync) {
    private val lock = Any()
    private var surface: Surface? = null
    private var config: H264Config? = null
    private var codec: MediaCodec? = null
    private var output: Thread? = null

    @Volatile
    private var outputRunning = false
    private val rendered = RateMeter()

    /** Consecutive decoder start failures and when the next attempt is allowed (no retry storm on every IDR). */
    private var failures = 0
    private var nextAttemptAt = 0L

    fun renderedFps(nowMs: Long): Double = synchronized(rendered) { rendered.perSecond(nowMs) }

    /** New or vanished surface. The decoder is recreated at the next keyframe. */
    fun setSurface(s: Surface?) {
        synchronized(lock) {
            if (s === surface) return
            stopCodecLocked()
            surface = s
        }
    }

    /** New decoder configuration (SPS/PPS changed or a new connection). */
    fun configure(c: H264Config) {
        synchronized(lock) {
            stopCodecLocked()
            config = c
        }
    }

    /**
     * Queues one access unit. Returns false if it could not be decoded (no surface, decoder busy
     * or just recreated): the caller then waits for the next IDR.
     */
    fun queue(au: ByteArray, ptsUs: Long, keyFrame: Boolean): Boolean {
        synchronized(lock) {
            var c = codec
            if (c == null) {
                if (!keyFrame) return false
                c = startCodecLocked() ?: return false
            }
            return try {
                val index = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (index < 0) return false
                val buf: ByteBuffer = c.getInputBuffer(index) ?: return false
                if (au.size > buf.capacity()) {
                    c.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    return false
                }
                buf.clear()
                buf.put(au)
                c.queueInputBuffer(index, 0, au.size, ptsUs, 0)
                true
            } catch (e: IllegalStateException) {
                Log.w(TAG, "decoder input failed, restarting", e)
                stopCodecLocked()
                false
            }
        }
    }

    fun release() {
        synchronized(lock) {
            stopCodecLocked()
            config = null
        }
    }

    private fun startCodecLocked(): MediaCodec? {
        val s = surface ?: return null
        val cfg = config ?: return null
        if (!s.isValid) return null
        if (SystemClock.uptimeMillis() < nextAttemptAt) return null
        var c: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(MIME, cfg.width, cfg.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg.sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(cfg.pps))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(cfg.width * cfg.height, 256 * 1024))
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                setInteger(KEY_LOW_LATENCY, 1) // API 30+ decoders; ignored elsewhere
            }
            val created = MediaCodec.createDecoderByType(MIME)
            c = created
            created.configure(format, s, null, 0)
            created.start()
            codec = created
            failures = 0
            nextAttemptAt = 0
            outputRunning = true
            output = Thread({ drain(created) }, "companion-video-out").also { it.start() }
            Log.i(TAG, "decoder ${created.name} started for ${cfg.width}x${cfg.height}")
            created
        } catch (e: Exception) {
            // MediaCodec throws IOException / IllegalArgumentException / CodecException here.
            Log.e(TAG, "cannot start H.264 decoder", e)
            if (codec == null) c?.release() // created but never handed over: do not leak it
            stopCodecLocked()
            failures++
            if (failures >= FAILURES_BEFORE_BACKOFF) {
                nextAttemptAt = SystemClock.uptimeMillis() + minOf(MAX_BACKOFF_MS, 1_000L shl minOf(failures - FAILURES_BEFORE_BACKOFF, 5))
            }
            null
        }
    }

    private fun stopCodecLocked() {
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
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (outputRunning) {
            try {
                val index = c.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                if (index < 0) continue
                when (val d = sync.decide(info.presentationTimeUs, System.nanoTime())) {
                    is AvSync.Decision.Render -> {
                        c.releaseOutputBuffer(index, d.atNanos)
                        synchronized(rendered) { rendered.add(System.nanoTime() / 1_000_000) }
                    }
                    AvSync.Decision.Drop -> c.releaseOutputBuffer(index, false)
                }
            } catch (_: IllegalStateException) {
                return // codec stopped under us
            }
        }
    }

    private companion object {
        const val TAG = "CompanionVideo"
        const val MIME = "video/avc"
        const val KEY_LOW_LATENCY = "low-latency"
        const val INPUT_TIMEOUT_US = 20_000L
        const val OUTPUT_TIMEOUT_US = 10_000L
        const val FAILURES_BEFORE_BACKOFF = 3
        const val MAX_BACKOFF_MS = 30_000L
    }
}
