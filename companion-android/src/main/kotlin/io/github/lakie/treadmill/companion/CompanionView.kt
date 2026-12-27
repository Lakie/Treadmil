package io.github.lakie.treadmill.companion

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import io.github.lakie.treadmill.companion.core.ContentRect
import io.github.lakie.treadmill.companion.core.Letterbox
import io.github.lakie.treadmill.companion.core.TouchMapper
import io.github.lakie.treadmill.companion.core.TouchPointer
import kotlin.math.roundToInt

/**
 * The companion's picture with the aspect ratio kept (black bars), and touches sent back.
 *
 * Put it into the central area of the shell (`CenterContent.CompanionStream`) and call
 * [attach] with a started [CompanionSession]; [detach] (or attaching another session) gives the
 * surface back. Touches on the bars are clamped to the picture's edge.
 */
public class CompanionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    private val surfaceView = SurfaceView(context)
    private var session: CompanionSession? = null
    private var holderReady = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var content = ContentRect(0f, 0f, 0f, 0f)

    private val stateListener = object : CompanionSession.Listener {
        override fun onState(state: CompanionState) {
            setVideoSize(state.videoWidth, state.videoHeight)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                holderReady = true
                session?.setSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                holderReady = false
                session?.setSurface(null) // releases the decoder before the surface goes away
            }
        })
        isClickable = true
    }

    public fun attach(s: CompanionSession) {
        if (s === session) return
        detach()
        session = s
        s.addListener(stateListener)
        if (holderReady) s.setSurface(surfaceView.holder.surface)
    }

    public fun detach() {
        val s = session ?: return
        s.sendTouch(emptyList())
        s.removeListener(stateListener)
        s.setSurface(null)
        session = null
    }

    /** Normally driven by the session; public for previews and tests. */
    public fun setVideoSize(width: Int, height: Int) {
        if (width == videoWidth && height == videoHeight) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val rect = Letterbox.fit(measuredWidth, measuredHeight, videoWidth, videoHeight)
        surfaceView.measure(
            MeasureSpec.makeMeasureSpec(rect.width.roundToInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(rect.height.roundToInt(), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        content = Letterbox.fit(right - left, bottom - top, videoWidth, videoHeight)
        surfaceView.layout(
            content.left.roundToInt(),
            content.top.roundToInt(),
            content.right.roundToInt(),
            content.bottom.roundToInt(),
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = session ?: return super.onTouchEvent(event)
        val action = event.actionMasked
        val lifted = when (action) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> -2 // all
            MotionEvent.ACTION_POINTER_UP -> event.actionIndex
            else -> -1
        }
        val pointers = ArrayList<TouchPointer>(event.pointerCount)
        if (lifted != -2) {
            for (i in 0 until event.pointerCount) {
                if (i == lifted) continue
                val n = TouchMapper.normalize(event.getX(i), event.getY(i), content) ?: continue
                pointers += TouchPointer(event.getPointerId(i), n.first, n.second)
            }
        }
        s.sendTouch(pointers)
        if (action == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        session?.sendTouch(emptyList())
        super.onDetachedFromWindow()
    }
}
