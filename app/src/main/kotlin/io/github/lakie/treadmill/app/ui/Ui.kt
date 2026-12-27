package io.github.lakie.treadmill.app.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Токени специфікації Юксі (розділ 7). Темна тема — єдина у v1. */
object Palette {
    const val BG = 0xFF0B0F14.toInt()
    const val SURFACE = 0xFF141A22.toInt()
    const val SURFACE_2 = 0xFF1C2430.toInt()
    const val SURFACE_3 = 0xFF263142.toInt()
    const val LINE = 0xFF2E3A4C.toInt()
    const val TEXT = 0xFFF2F5F8.toInt()
    const val TEXT_2 = 0xFFB4BFCC.toInt()
    const val TEXT_3 = 0xFF8593A5.toInt()
    const val SPEED = 0xFF38D3F2.toInt()
    const val INCLINE = 0xFFFFB547.toInt()
    const val PRIMARY = 0xFF1FB46A.toInt()
    const val ON_PRIMARY = 0xFF04150C.toInt()
    const val DANGER = 0xFFE5484D.toInt()
    const val DANGER_BG = 0xFF2A0E10.toInt()
    const val WARN = 0xFFFFB547.toInt()
    const val ON_WARN = 0xFF1A1100.toInt()

    /** Кольори профілів (аватар-літера). */
    val PROFILE = intArrayOf(0xFF38D3F2.toInt(), 0xFFFFB547.toInt(), 0xFF3DDC84.toInt(), 0xFFB18CFF.toInt(), 0xFFFF7EB6.toInt(), 0xFF4DA3FF.toInt())
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

fun View.dp(v: Int): Int = context.dp(v)

fun rounded(color: Int, radiusPx: Int, strokeColor: Int? = null, strokePx: Int = 0, dashPx: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        setCornerRadius(radiusPx.toFloat())
        if (strokeColor != null) {
            if (dashPx > 0) setStroke(strokePx, strokeColor, dashPx.toFloat(), dashPx.toFloat()) else setStroke(strokePx, strokeColor)
        }
    }

private fun pressable(normal: Drawable, pressed: Drawable): Drawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), pressed)
    addState(intArrayOf(), normal)
}

fun Context.label(text: CharSequence = "", sizeDp: Int = 24, color: Int = Palette.TEXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp.toFloat())
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
    }

/**
 * Кнопка-текст з токенами (ціль ≥ 64 dp). Дотики крізь чужі вікна поверх ігноруються
 * (захист від tapjacking), як і в діалозі згоди.
 */
fun Context.button(
    text: CharSequence,
    sizeDp: Int = 26,
    bg: Int = Palette.SURFACE_3,
    fg: Int = Palette.TEXT,
    radiusDp: Int = 12,
    stroke: Int? = null,
    dashed: Boolean = false,
    /** Фон стану «вибрано» (`isSelected`, UI rev 7, 16.3): суцільний, без рамки; текст — [Palette.BG]. */
    selectedBg: Int? = null,
    onClick: () -> Unit,
): TextView = label(text, sizeDp, fg, bold = true).apply {
    gravity = Gravity.CENTER
    minHeight = dp(64)
    minWidth = dp(64)
    setPadding(dp(16), 0, dp(16), 0)
    val r = dp(radiusDp)
    val strokePx = if (stroke != null) dp(2) else 0
    val dash = if (dashed) dp(6) else 0
    background = if (selectedBg == null) {
        pressable(rounded(bg, r, stroke, strokePx, dash), rounded(lighten(bg), r, stroke, strokePx, dash))
    } else {
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_selected, android.R.attr.state_pressed), rounded(lighten(selectedBg), r))
            addState(intArrayOf(android.R.attr.state_selected), rounded(selectedBg, r))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(lighten(bg), r, stroke, strokePx, dash))
            addState(intArrayOf(), rounded(bg, r, stroke, strokePx, dash))
        }.also {
            setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                    intArrayOf(Palette.BG, fg),
                ),
            )
        }
    }
    isClickable = true
    filterTouchesWhenObscured = true
    setOnClickListener { onClick() }
}

fun lighten(c: Int): Int {
    val a = c ushr 24
    if (a == 0) return 0x33FFFFFF
    fun ch(shift: Int) = minOf(255, ((c shr shift) and 0xFF) + 28)
    return (a shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/** Увімкнути/вимкнути з видимим станом (40 % — як `stale`). */
fun View.setActive(active: Boolean) {
    isEnabled = active
    alpha = if (active) 1f else 0.4f
}

fun lp(w: Int, h: Int, weight: Float = 0f): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h, weight)

fun flp(w: Int, h: Int, gravity: Int = Gravity.NO_GRAVITY): FrameLayout.LayoutParams = FrameLayout.LayoutParams(w, h, gravity)

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.vertical(gravity: Int = Gravity.NO_GRAVITY): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    this.gravity = gravity
}

fun Context.horizontal(gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    this.gravity = gravity
}

fun LinearLayout.space(sizePx: Int) {
    addView(View(context), if (orientation == LinearLayout.HORIZONTAL) lp(sizePx, 1) else lp(1, sizePx))
}

fun LinearLayout.fill() {
    addView(View(context), if (orientation == LinearLayout.HORIZONTAL) lp(0, 1, 1f) else lp(1, 0, 1f))
}
