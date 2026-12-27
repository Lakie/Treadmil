package io.github.lakie.treadmill.companion.core

/**
 * Maps the AudioTrack's playback position back to stream time.
 *
 * Every decoded buffer written to the track is recorded with its PTS and the number of frames
 * written before it. `AudioTrack.getTimestamp()` gives (framePosition, nanoTime): the frame
 * that was heard at nanoTime. Together that gives "which PTS is audible now".
 */
public class AudioClock(private val sampleRate: Int, private val maxAnchors: Int = 64) {
    private val anchorFrames = LongArray(maxAnchors)
    private val anchorPts = LongArray(maxAnchors)
    private var count = 0
    private var head = 0

    /** Total frames written to the track since [reset]. */
    public var framesWritten: Long = 0
        private set

    public fun reset() {
        count = 0
        head = 0
        framesWritten = 0
    }

    public fun onWrite(ptsUs: Long, frames: Int) {
        anchorFrames[head] = framesWritten
        anchorPts[head] = ptsUs
        head = (head + 1) % maxAnchors
        if (count < maxAnchors) count++
        framesWritten += frames
    }

    /** Stream time (µs) of the frame at [framePosition], or null if it is not covered by the anchors. */
    public fun ptsAtFrame(framePosition: Long): Long? {
        if (count == 0) return null
        var bestFrames = Long.MIN_VALUE
        var bestPts = 0L
        for (k in 0 until count) {
            val f = anchorFrames[k]
            if (f <= framePosition && f > bestFrames) {
                bestFrames = f
                bestPts = anchorPts[k]
            }
        }
        if (bestFrames == Long.MIN_VALUE) return null
        return bestPts + (framePosition - bestFrames) * 1_000_000L / sampleRate
    }

    /** Audio queued in the track and not yet heard, in µs. */
    public fun bufferedUs(playedFrames: Long): Long =
        maxOf(0, framesWritten - playedFrames) * 1_000_000L / sampleRate
}

/**
 * Decides when a decoded video frame is shown.
 *
 * Without an audio clock: as soon as it is decoded (lowest latency). With one: at the moment its
 * PTS matches the audible audio, so the picture waits for the AudioTrack (BT on the console adds
 * 150–250 ms). Frames later than [maxLateUs] are dropped; an absurd lead (> [maxEarlyUs]) means the
 * clocks disagree (stream restart), so the frame is shown at once instead of freezing the picture.
 */
public class AvSync(
    private val maxLateUs: Long = 80_000,
    private val maxEarlyUs: Long = 500_000,
) {
    public sealed class Decision {
        /** Release the output buffer for rendering at [atNanos] (`MediaCodec.releaseOutputBuffer(i, atNanos)`). */
        public data class Render(val atNanos: Long) : Decision()

        public object Drop : Decision()
    }

    /** (pts, at) written by the audio thread, read by the video thread: one immutable pair. */
    private class Clock(val ptsUs: Long, val atNanos: Long)

    @Volatile
    private var clock: Clock? = null

    public val hasAudioClock: Boolean get() = clock != null

    /** The audio sample with stream time [ptsUs] was audible at system time [atNanos]. */
    public fun onAudioClock(ptsUs: Long, atNanos: Long) {
        clock = Clock(ptsUs, atNanos)
    }

    public fun clearAudioClock() {
        clock = null
    }

    public fun decide(framePtsUs: Long, nowNanos: Long): Decision {
        val c = clock ?: return Decision.Render(nowNanos)
        val audioNowUs = c.ptsUs + (nowNanos - c.atNanos) / 1_000
        val leadUs = framePtsUs - audioNowUs
        return when {
            leadUs < -maxLateUs -> Decision.Drop
            leadUs > maxEarlyUs -> Decision.Render(nowNanos)
            leadUs <= 0 -> Decision.Render(nowNanos)
            else -> Decision.Render(nowNanos + leadUs * 1_000)
        }
    }
}

/** Frames (or bytes) per second over a sliding window, for the diagnostics overlay. */
public class RateMeter(private val windowMs: Long = 1_000) {
    private val times = ArrayDeque<Long>()
    private val amounts = ArrayDeque<Long>()
    private var sum = 0L

    public fun add(nowMs: Long, amount: Long = 1) {
        times.addLast(nowMs)
        amounts.addLast(amount)
        sum += amount
        trim(nowMs)
    }

    public fun perSecond(nowMs: Long): Double {
        trim(nowMs)
        return sum * 1000.0 / windowMs
    }

    private fun trim(nowMs: Long) {
        while (times.isNotEmpty() && nowMs - times.first() >= windowMs) {
            times.removeFirst()
            sum -= amounts.removeFirst()
        }
    }
}
