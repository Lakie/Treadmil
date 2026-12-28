package io.github.lakie.treadmill.app.panel

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lakie.treadmill.app.MainActivity
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.ui.HumanTap
import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import io.github.lakie.treadmill.app.ui.MATCH
import io.github.lakie.treadmill.app.ui.Results
import io.github.lakie.treadmill.app.ui.Palette
import io.github.lakie.treadmill.app.ui.WRAP
import io.github.lakie.treadmill.app.ui.button
import io.github.lakie.treadmill.app.ui.dp
import io.github.lakie.treadmill.app.ui.flp
import io.github.lakie.treadmill.app.ui.horizontal
import io.github.lakie.treadmill.app.ui.label
import io.github.lakie.treadmill.app.ui.lp
import io.github.lakie.treadmill.app.ui.rounded
import io.github.lakie.treadmill.app.ui.setActive
import io.github.lakie.treadmill.app.ui.space
import io.github.lakie.treadmill.app.ui.vertical
import io.github.lakie.treadmill.console.ConsoleController
import io.github.lakie.treadmill.console.Layer
import io.github.lakie.treadmill.console.PanelLogic
import io.github.lakie.treadmill.console.PanelModel
import io.github.lakie.treadmill.console.PanelPrimary
import io.github.lakie.treadmill.console.WorkoutSummary

/**
 * Тонка панель поверх нативного застосунку на весь екран (специфікація 5.8, ADR Р13):
 * системне вікно `TYPE_SYSTEM_ALERT` 104 px знизу на всю ширину; решта дотиків — застосунку.
 * ⌄ ховає панель до «язичка» 72 px у правому нижньому куті. Відлік — коло 520 px по центру,
 * шар з прозорістю 0,8, дотиків не приймає. Гальмування — плашка вгорі.
 *
 * На стоп (подія 02 після руху) — медіаклавіша PAUSE і консоль на передній план з підсумком.
 * Ключ вийнято — консоль на передній план. Панель нічого не шле сама: лише кнопки людини.
 *
 * Дозвіл «поверх інших вікон» на API 23 — app-op: провізіонування
 * `adb shell appops set <пакет> SYSTEM_ALERT_WINDOW allow`.
 */
class PanelService : Service() {
    private lateinit var rt: ConsoleRuntime
    private lateinit var wm: WindowManager
    private var panel: View? = null
    private var tab: View? = null
    private var countdown: View? = null
    private var braking: View? = null
    private lateinit var refs: PanelRefs
    private var lastLayer = Layer.NONE

    private val onChange: () -> Unit = { render() }
    private val onFinish: (WorkoutSummary) -> Unit = { finished() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        rt = ConsoleRuntime.get(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        rt.addListener(onChange)
        rt.addFinishListener(onFinish)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        render()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        rt.removeListener(onChange)
        rt.removeFinishListener(onFinish)
        removeAll()
        super.onDestroy()
    }

    private fun canDraw(): Boolean = Settings.canDrawOverlays(this)

    private fun render() {
        val show = State.externalActive && !State.consoleVisible
        if (!show) {
            removeAll()
            if (!State.externalActive) stopSelf()
            return
        }
        // Ключ вийнято — консоль на передній план, на весь екран; навіть без дозволу на вікна поверх.
        val layer = rt.machine.screen().layer
        if (layer == Layer.KEY_OUT && lastLayer != Layer.KEY_OUT) bringConsole()
        lastLayer = layer
        if (!canDraw()) {
            if (!State.warnedNoOverlay) {
                State.warnedNoOverlay = true
                Log.w(TAG, "немає дозволу SYSTEM_ALERT_WINDOW: appops set $packageName SYSTEM_ALERT_WINDOW allow")
            }
            return
        }
        val t = rt.telemetry
        val m = PanelLogic.model(t)
        if (State.collapsed) {
            removeView(panel).also { panel = null }
            if (tab == null) tab = addTab()
        } else {
            removeView(tab).also { tab = null }
            if (panel == null) panel = addPanel()
        }
        refs.speed.text = m.speed
        refs.incline.text = "${m.incline} %"
        refs.time.text = m.time
        // Привид — мінімум на тонкій панелі: «+35 м» поруч із дистанцією (лише текст, docs/dev/ghost-runner.md).
        refs.distance.text = rt.ghost.status?.let { "${m.distance} · ${io.github.lakie.treadmill.console.ghost.GhostText.short(it)}" } ?: m.distance
        refs.pulse.text = "♥ ${m.heartRate}"
        refs.tabText.text = "${m.speed} · ${m.time}"
        shownModel = m
        // «Стоп» приймає дотик навіть під чужим вікном; «Старт» — ні (захист від tapjacking).
        refs.primary.filterTouchesWhenObscured = m.primary == PanelPrimary.START
        refs.primary.text = if (m.primary == PanelPrimary.STOP) "Стоп" else "Старт"
        refs.primary.background = rounded(if (m.primary == PanelPrimary.STOP) Palette.DANGER else Palette.PRIMARY, dp(12))
        refs.primary.setTextColor(if (m.primary == PanelPrimary.STOP) Palette.TEXT else Palette.ON_PRIMARY)
        listOf(refs.speedDown, refs.speedUp, refs.inclineDown, refs.inclineUp).forEach { it.setActive(m.controlsEnabled) }
        refs.root?.alpha = if (m.staleBanner) 0.7f else 1f

        val digit = m.countdownDigit
        if (digit != null) {
            if (countdown == null) countdown = addCountdown()
            refs.digit.text = digit.toString()
        } else {
            removeView(countdown).also { countdown = null }
        }
        val brakingText = m.brakingText
        if (brakingText != null) {
            if (braking == null) braking = addBraking()
            refs.brakingText.text = brakingText
        } else {
            removeView(braking).also { braking = null }
        }
    }

    /** Кінець тренування поверх чужого застосунку: PAUSE медіа, підсумок на консолі. */
    private fun finished() {
        if (!State.externalActive || State.consoleVisible) return
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        bringConsole()
    }

    private fun bringConsole() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    private fun params(w: Int, h: Int, gravity: Int, touchable: Boolean = true): WindowManager.LayoutParams {
        @Suppress("DEPRECATION") // TYPE_SYSTEM_ALERT — штатний тип для API 23 (targetSdk 23).
        val type = WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(w, h, type, flags, PixelFormat.TRANSLUCENT).apply { this.gravity = gravity }
    }

    private fun add(view: View, p: WindowManager.LayoutParams): View? = try {
        wm.addView(view, p)
        view
    } catch (e: RuntimeException) {
        Log.w(TAG, "вікно панелі", e) // BadTokenException / немає дозволу
        null
    }

    private fun removeView(v: View?) {
        if (v == null) return
        try {
            wm.removeView(v)
        } catch (_: RuntimeException) {
            // уже знято
        }
    }

    private fun removeAll() {
        listOf(panel, tab, countdown, braking).forEach(::removeView)
        panel = null
        tab = null
        countdown = null
        braking = null
    }

    private fun addPanel(): View? {
        val c = this
        val row = horizontal().apply {
            setBackgroundColor((Palette.SURFACE and 0x00FFFFFF) or 0xF0000000.toInt())
            setPadding(dp(16), 0, dp(16), 0)
        }
        val ctl = rt.controller
        refs.inclineDown = c.button("▼", 28, onClick = { ctl.inclineStep(-1) }).also { row.addView(it, lp(dp(72), dp(72))) }
        refs.incline = c.label("0 %", 40, Palette.INCLINE, bold = true).apply { gravity = Gravity.CENTER }.also { row.addView(it, lp(dp(120), WRAP)) }
        refs.inclineUp = c.button("▲", 28, onClick = { ctl.inclineStep(1) }).also { row.addView(it, lp(dp(72), dp(72))) }
        row.space(dp(32))
        refs.time = metric(row, "Час")
        refs.distance = metric(row, "Км")
        refs.pulse = metric(row, "Пульс")
        row.space(dp(24))
        refs.speedDown = c.button("−", 32, onClick = { ctl.speedStep(-ConsoleController.SPEED_STEP) }).also { row.addView(it, lp(dp(72), dp(72))) }
        refs.speed = c.label("0,0", 44, Palette.SPEED, bold = true).apply { gravity = Gravity.CENTER }.also { row.addView(it, lp(dp(140), WRAP)) }
        refs.speedUp = c.button("+", 32, onClick = { ctl.speedStep(ConsoleController.SPEED_STEP) }).also { row.addView(it, lp(dp(72), dp(72))) }
        row.addView(View(c), lp(0, 1, 1f))
        row.addView(c.button("Повернутися", 24, onClick = { back() }), lp(WRAP, dp(72)))
        row.space(dp(16))
        refs.primary = c.button("Стоп", 30, Palette.DANGER, onClick = {}).also { row.addView(it, lp(dp(180), dp(80))) }
        refs.primary.onHumanTap { tap -> primary(tap) }
        row.space(dp(16))
        row.addView(c.button("⌄", 30, onClick = { collapse(true) }).apply { contentDescription = "Згорнути" }, lp(dp(72), dp(72)))
        refs.root = row
        return add(row, params(MATCH, dp(PANEL_HEIGHT), Gravity.BOTTOM))
    }

    private fun metric(row: LinearLayout, name: String): TextView {
        val col = vertical(Gravity.CENTER)
        col.addView(label(name, 18, Palette.TEXT_3).apply { gravity = Gravity.CENTER })
        val v = label("—", 36, Palette.TEXT, bold = true).apply { gravity = Gravity.CENTER }
        col.addView(v)
        row.addView(col, lp(dp(150), WRAP))
        return v
    }

    private fun addTab(): View? {
        val row = horizontal().apply {
            background = rounded((Palette.SURFACE and 0x00FFFFFF) or 0xF0000000.toInt(), dp(12))
            setPadding(dp(16), 0, dp(8), 0)
        }
        refs.tabText = label("", 28, Palette.SPEED, bold = true).also { row.addView(it, lp(WRAP, WRAP)) }
        row.space(dp(8))
        // «■» на язичку — Стоп одним дотиком, навіть коли панель згорнута.
        row.addView(button("■", 28, Palette.DANGER, onClick = {}).apply {
            contentDescription = "Стоп"
            onHumanTap { tap -> rt.stop(tap) } // STOP-ALLOWED: «■» на язичку панелі
        }, lp(dp(72), dp(72)))
        row.space(dp(8))
        row.addView(button("⌃", 30, onClick = { collapse(false) }).apply { contentDescription = "Розгорнути" }, lp(dp(72), dp(72)))
        return add(row, params(WRAP, dp(TAB_HEIGHT), Gravity.BOTTOM or Gravity.END))
    }

    private fun addCountdown(): View? {
        val size = dp(520)
        val box = FrameLayout(this).apply {
            alpha = 0.8f // прозорість шару ≤ 0,8 за специфікацією (5.8); читабельність — темна підкладка підпису
            background = rounded(0xD0000000.toInt(), size / 2)
        }
        val col = vertical(Gravity.CENTER)
        refs.digit = label("3", 240, Palette.SPEED, bold = true).apply { gravity = Gravity.CENTER }
        col.addView(refs.digit, lp(WRAP, WRAP))
        // Підпис — на темній підкладці і в межах кола (вписаний квадрат ~0,7 діаметра), з переносом.
        col.addView(label("Полотно рушить повільно — 0,3 км/год", 24, Palette.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            background = rounded(0xE0000000.toInt(), dp(12))
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }, lp((size * 0.68f).toInt(), WRAP))
        box.addView(col, flp(MATCH, MATCH, Gravity.CENTER))
        return add(box, params(size, size, Gravity.CENTER, touchable = false))
    }

    private fun addBraking(): View? {
        val bar = label("", 28, Palette.ON_WARN, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Palette.WARN, dp(12))
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        refs.brakingText = bar
        return add(bar, params(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, touchable = false).apply { y = dp(96) })
    }

    /** Що зараз написано на головній кнопці; дотик виконує саме це (BUG-20), а не свіжу телеметрію. */
    private var shownModel: PanelModel? = null

    private fun primary(tap: HumanTap) {
        val m = shownModel ?: return
        if (m.primary == PanelPrimary.STOP) rt.stop(tap) else startOrAsk() // STOP-ALLOWED: «Стоп» тонкої панелі
    }

    /**
     * «Старт» панелі: вибрано програму, але не запущено — START не шлемо, а виводимо консоль
     * наперед і питаємо там «Почати «…»» чи «Вільний старт» (UX-баг 1157).
     */
    private fun startOrAsk() {
        if (rt.programChoice == null) return Results.start(this, rt) { rt.controller.start() }
        State.externalActive = false
        bringConsole()
        render()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ rt.askProgramChoice?.invoke() }, ASK_DELAY_MS)
    }

    private fun back() {
        State.externalActive = false
        bringConsole()
        render()
    }

    private fun collapse(hide: Boolean) {
        State.collapsed = hide
        render()
    }

    /** Посилання на view панелі; переживають перебудову вікон. */
    private class PanelRefs(context: Context) {
        var root: View? = null
        var speed = TextView(context)
        var incline = TextView(context)
        var time = TextView(context)
        var distance = TextView(context)
        var pulse = TextView(context)
        var tabText = TextView(context)
        var digit = TextView(context)
        var brakingText = TextView(context)
        var primary: TextView = TextView(context)
        var speedDown: View = View(context)
        var speedUp: View = View(context)
        var inclineDown: View = View(context)
        var inclineUp: View = View(context)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        refs = PanelRefs(base)
    }

    /** Стан панелі на весь процес консолі. Головний потік. */
    object State {
        /** Ми відкрили чужий застосунок і людина ще не повернулась «Повернутися». */
        var externalActive = false

        /** Консоль (MainActivity) на екрані. */
        var consoleVisible = false

        /** ⌄ — до кінця сесії застосунку. */
        var collapsed = false
        var warnedNoOverlay = false

        /** Що відкривали останнім — для «Повернутися до …» на підсумку. */
        var lastLabel: String? = null
        var lastIntent: Intent? = null
    }

    companion object {
        private const val TAG = "PanelService"
        private const val ASK_DELAY_MS = 400L
        const val PANEL_HEIGHT = 104
        const val TAB_HEIGHT = 72

        fun externalOpened(context: Context, label: String, intent: Intent) {
            if (State.lastLabel != label) State.collapsed = false
            State.externalActive = true
            State.lastLabel = label
            State.lastIntent = intent
            context.startService(Intent(context, PanelService::class.java))
        }

        fun externalClosed(context: Context) {
            State.externalActive = false
            context.startService(Intent(context, PanelService::class.java))
        }

        fun consoleVisible(context: Context, visible: Boolean) {
            State.consoleVisible = visible
            if (State.externalActive) context.startService(Intent(context, PanelService::class.java))
        }
    }
}
