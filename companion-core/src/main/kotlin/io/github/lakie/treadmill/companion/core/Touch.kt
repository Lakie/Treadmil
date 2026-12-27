package io.github.lakie.treadmill.companion.core

import kotlin.math.roundToInt

/** Where the video frame sits inside the view (view pixels). */
public data class ContentRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

public object Letterbox {
    /** Largest rect with the content's aspect ratio that fits in the view, centred ("fit"). */
    public fun fit(viewWidth: Int, viewHeight: Int, contentWidth: Int, contentHeight: Int): ContentRect {
        if (viewWidth <= 0 || viewHeight <= 0) return ContentRect(0f, 0f, 0f, 0f)
        if (contentWidth <= 0 || contentHeight <= 0) {
            return ContentRect(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        }
        val scale = minOf(viewWidth.toFloat() / contentWidth, viewHeight.toFloat() / contentHeight)
        val w = contentWidth * scale
        val h = contentHeight * scale
        return ContentRect((viewWidth - w) / 2f, (viewHeight - h) / 2f, w, h)
    }
}

public object TouchMapper {
    /**
     * View coordinates -> 0..NORM_MAX in the stream frame. Points on the bars are clamped to the
     * nearest edge, so a finger that slides off the picture stays tracked. Null if [rect] is empty.
     */
    public fun normalize(x: Float, y: Float, rect: ContentRect): Pair<Int, Int>? {
        if (rect.width <= 0f || rect.height <= 0f) return null
        val nx = ((x - rect.left) / rect.width).coerceIn(0f, 1f)
        val ny = ((y - rect.top) / rect.height).coerceIn(0f, 1f)
        return (nx * ControlCodec.NORM_MAX).roundToInt() to (ny * ControlCodec.NORM_MAX).roundToInt()
    }

    /** True if the point is on the picture (not on the letterbox bars). */
    public fun isInside(x: Float, y: Float, rect: ContentRect): Boolean =
        x >= rect.left && x < rect.right && y >= rect.top && y < rect.bottom
}

/**
 * Coalesces touch frames: changes of the finger set (down/up) go out immediately, pure moves at
 * most once per [minIntervalMs]. The last held-back move is returned by [poll] when it is due.
 */
public class TouchThrottle(private val minIntervalMs: Long = 16) {
    private var lastSentAt = Long.MIN_VALUE / 2
    private var lastIds: Set<Int> = emptySet()
    private var lastSent: List<TouchPointer>? = null
    private var pending: List<TouchPointer>? = null

    /** Returns the frame to send now, or null if it was held back (see [poll]). */
    public fun offer(pointers: List<TouchPointer>, nowMs: Long): List<TouchPointer>? {
        val ids = pointers.mapTo(HashSet()) { it.id }
        val setChanged = ids != lastIds
        if (!setChanged && pointers == lastSent) return null
        if (setChanged || nowMs - lastSentAt >= minIntervalMs) {
            return send(pointers, ids, nowMs)
        }
        pending = pointers
        return null
    }

    /** A held-back move whose time has come, or null. */
    public fun poll(nowMs: Long): List<TouchPointer>? {
        val p = pending ?: return null
        if (nowMs - lastSentAt < minIntervalMs) return null
        return send(p, p.mapTo(HashSet()) { it.id }, nowMs)
    }

    /** Milliseconds until [poll] has something, or -1 if nothing is pending. */
    public fun delayUntilDueMs(nowMs: Long): Long =
        if (pending == null) -1 else maxOf(0, minIntervalMs - (nowMs - lastSentAt))

    public fun reset() {
        lastSentAt = Long.MIN_VALUE / 2
        lastIds = emptySet()
        lastSent = null
        pending = null
    }

    private fun send(p: List<TouchPointer>, ids: Set<Int>, nowMs: Long): List<TouchPointer> {
        lastSentAt = nowMs
        lastIds = ids
        lastSent = p
        pending = null
        return p
    }
}
