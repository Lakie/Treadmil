package io.github.lakie.treadmill.app.ui

import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lakie.treadmill.app.console.ClockWatch
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.ConsoleController
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.HeartZones
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.route.RoutePhase
import io.github.lakie.treadmill.console.ProgramTrace
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Сторінка в центральному вікні A2. */
abstract class PageView(val shell: Shell) {
    val activity: Activity get() = shell.activity
    val rt: ConsoleRuntime get() = shell.rt
    abstract val view: View
    open fun onShow() {}
    open fun onHide() {}
    open fun render() {}
}

/**
 * Каркас A2 (специфікація 6, A2): статус-бар 72, ліва навігація 152, центр, права смуга 232 з
 * чотирма плитками, нижня смуга керування 120. Шари стану доріжки (відлік, гальмування,
 * підсумок, ключ, немає зв'язку) — поверх. Класичні View: Compose в ADR не вирішено (С1).
 */
class Shell(val activity: Activity, val rt: ConsoleRuntime) {
    val root = FrameLayout(activity).apply {
        setBackgroundColor(Palette.BG)
        // Фокус за замовчуванням — на корінь, а не в перше поле вводу якоїсь сторінки (Gboard сам не відкривається).
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
    }
    private val a = activity
    private val center = FrameLayout(a)
    private val pages = LinkedHashMap<Page, PageView>()
    private var shown: Page? = null
    private var keyboardMoving = false

    // Статус-бар
    private val profileChip = a.label("", 24, Palette.TEXT, bold = true)
    private val pageTitle = a.label("", 26, Palette.TEXT_2)
    private val linkPill = a.label("", 22, Palette.TEXT_2)
    private val clock = a.label("", 26, Palette.TEXT, bold = true)
    private var shownProfile: io.github.lakie.treadmill.console.Profile? = null
    // Музика з флешки: ⏮ ⏯ ⏭, гучність, назва — на всіх вкладках (docs/dev/usb-media.md).
    private val musicBar = io.github.lakie.treadmill.app.usb.MusicBar(activity)

    // Права смуга
    private val rightStrip = a.vertical()
    private val speedTile = Tile(a, "Швидкість", "км/год", Palette.SPEED)
    private val timeTile = Tile(a, "Час", "", Palette.TEXT)
    private val distanceTile = Tile(a, "Дистанція", "км", Palette.TEXT)
    private val pulseTile = Tile(a, "Пульс", "уд/хв", Palette.TEXT)

    // Нижня смуга
    private val controlStrip = a.horizontal()
    private val footer = a.label("Аварійна зупинка — ключ безпеки або кнопка ■ на панелі доріжки.", 24, Palette.TEXT_3).apply {
        gravity = Gravity.CENTER
    }
    private val inclineValue = a.label("0 %", 36, Palette.INCLINE, bold = true).apply { gravity = Gravity.CENTER }
    private val speedValue = a.label("0,0", 36, Palette.SPEED, bold = true).apply { gravity = Gravity.CENTER }
    private val motionControls = ArrayList<View>()
    private lateinit var pauseButton: View

    // Банери
    private val staleBanner = banner("Немає зв'язку — цифри не оновлюються. Зупинка — кнопкою ■ або ключем.", Palette.WARN, Palette.ON_WARN)
    private val pausedBanner = a.horizontal(Gravity.CENTER)
    private val pausedText = a.label("", 24, Palette.ON_WARN, bold = true)
    private val programBanner = banner("", Palette.PRIMARY, Palette.ON_PRIMARY)
    private var dismissedBanner: String? = null

    private val layers = Layers(this)
    private val nav = LinkedHashMap<Page, TextView>()
    private val navIcons = HashMap<Page, android.graphics.drawable.Drawable>()
    private val navIconColor = HashMap<Page, Int>()

    // Підсвітка пресетів (UI rev 7, 16.3): ключі — десяті км/год і %.
    private val speedPresetViews = LinkedHashMap<Int, View>()
    private val inclinePresetViews = LinkedHashMap<Int, View>()
    private val speedHighlight = io.github.lakie.treadmill.console.PresetHighlight()
    private val inclineHighlight = io.github.lakie.treadmill.console.PresetHighlight()

    init {
        val column = a.vertical()
        column.addView(statusBar(), lp(MATCH, a.dp(72)))
        val body = a.horizontal(Gravity.NO_GRAVITY)
        body.addView(navigation(), lp(a.dp(152), MATCH))
        // Банер програми — компактний рядок над вмістом сторінки, не поверх вкладок (run-1102.md, 5).
        val centerColumn = a.vertical()
        programBanner.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(8))
        centerColumn.addView(programBanner, lp(MATCH, WRAP).apply { leftMargin = a.dp(16); rightMargin = a.dp(16); topMargin = a.dp(8) })
        centerColumn.addView(center, lp(MATCH, 0, 1f))
        body.addView(centerColumn, lp(0, MATCH, 1f))
        buildRightStrip()
        body.addView(rightStrip, lp(a.dp(232), MATCH))
        column.addView(body, lp(MATCH, 0, 1f))
        buildControlStrip()
        column.addView(controlStrip, lp(MATCH, a.dp(120)))
        column.addView(footer, lp(MATCH, a.dp(48)))
        root.addView(column, flp(MATCH, MATCH))

        pausedBanner.background = rounded(Palette.WARN, a.dp(12))
        pausedBanner.setPadding(a.dp(24), a.dp(8), a.dp(8), a.dp(8))
        pausedBanner.addView(pausedText)
        pausedBanner.space(a.dp(24))
        pausedBanner.addView(a.button("Продовжити", 24, Palette.ON_WARN, Palette.WARN) {}.apply {
            onHumanTap(filterObscured = true) { tap -> Results.toast(a, rt.resumeProgram(tap)) }
        })
        root.addView(staleBanner, flp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = a.dp(84) })
        root.addView(pausedBanner, flp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = a.dp(84) })
        // Дотик ховає банер програми (рух не змінює).
        programBanner.setOnClickListener {
            dismissedBanner = programBanner.text.toString()
            programBanner.visibility = View.GONE
        }
        layers.attach(root)

        pages[Page.HOME] = HomePage(this)
        pages[Page.WORKOUT] = WorkoutPage(this)
        pages[Page.MEDIA] = MediaPage(this)
        pages[Page.HISTORY] = HistoryPage(this)
        pages[Page.PROFILES] = ProfilesPage(this)
        pages[Page.SETTINGS] = SettingsPage(this)
        pages[Page.ALL_APPS] = AllAppsPage(this)
        pages[Page.PROGRAMS] = ProgramsPage(this)
        pages.values.forEach { center.addView(it.view.apply { visibility = View.GONE }, flp(MATCH, MATCH)) }
    }

    fun navigate(page: Page) {
        Keyboard.hide(a)
        rt.machine.navigate(page)
        render()
    }

    fun page(p: Page): PageView? = pages[p]

    /** Екран сховано (чужий застосунок, HOME іншого лаунчера): сторінка звільняє вікна поверх. */
    fun onStop() {
        shown?.let { pages[it]?.onHide() }
        shown?.let { pages[it]?.view?.visibility = View.GONE }
        shown = null
    }

    private fun banner(text: String, bg: Int, fg: Int): TextView = a.label(text, 24, fg, bold = true).apply {
        background = rounded(bg, a.dp(12))
        setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16))
        visibility = View.GONE
    }

    private fun statusBar(): View {
        val bar = a.horizontal().apply {
            setBackgroundColor(Palette.SURFACE)
            setPadding(a.dp(16), 0, a.dp(24), 0)
        }
        profileChip.apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = a.dp(56)
            setPadding(a.dp(8), 0, a.dp(20), 0)
            background = rounded(Palette.SURFACE_2, a.dp(28))
            compoundDrawablePadding = a.dp(12)
            isClickable = true
            contentDescription = "Змінити профіль"
            setOnClickListener { navigate(Page.PROFILES) }
        }
        bar.addView(profileChip, lp(WRAP, a.dp(56)))
        bar.space(a.dp(24))
        bar.addView(pageTitle)
        bar.fill()
        bar.addView(musicBar.view)
        bar.space(a.dp(24))
        bar.addView(linkPill)
        bar.space(a.dp(32))
        // Годинник R804 без батарейки RTC: до часу з мережі — «--:--» (docs/dev/clock.md); дотик — підказка.
        clock.setOnClickListener {
            if (!ClockWatch.isValid) android.widget.Toast.makeText(activity, NO_NETWORK_TIME, android.widget.Toast.LENGTH_LONG).show()
        }
        bar.addView(clock)
        return bar
    }

    private fun navigation(): View {
        val col = a.vertical(Gravity.CENTER_HORIZONTAL).apply {
            setBackgroundColor(Palette.SURFACE)
            setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12))
        }
        // UI rev 7 (16.1–16.2): значок — окремий vector drawable 48 dp (фігура ~40 dp), однобарвний
        // (шрифтові ☺ ⚙ ▶ на Android 6 могли малюватися кольоровими emoji); підпис — один рядок.
        listOf(
            Triple(Page.HOME, io.github.lakie.treadmill.R.drawable.nav_home, "Дім"),
            Triple(Page.PROFILES, io.github.lakie.treadmill.R.drawable.nav_profile, "Профіль"),
            Triple(Page.WORKOUT, io.github.lakie.treadmill.R.drawable.nav_workout, "Тренування"),
            Triple(Page.MEDIA, io.github.lakie.treadmill.R.drawable.nav_media, "Медіа"),
            Triple(Page.HISTORY, io.github.lakie.treadmill.R.drawable.nav_history, "Історія"),
            Triple(Page.SETTINGS, io.github.lakie.treadmill.R.drawable.nav_settings, "Налаштування"),
        ).forEach { (page, iconRes, text) ->
            // Довгий підпис («Налаштування») не вміщався у вузьку смугу й переносився посеред слова.
            val b = a.button(text, if (text.length > 10) 16 else 20, Palette.SURFACE, Palette.TEXT_2) { navigate(page) }.apply {
                maxLines = 1
                setPadding(0, a.dp(8), 0, a.dp(8))
                val icon = a.getDrawable(iconRes)!!.mutate().apply { setBounds(0, 0, a.dp(48), a.dp(48)) }
                icon.setTint(Palette.TEXT_2)
                setCompoundDrawables(null, icon, null, null)
                compoundDrawablePadding = a.dp(6)
                navIcons[page] = icon
                navIconColor[page] = Palette.TEXT_2
            }
            nav[page] = b
            col.addView(b, lp(MATCH, 0, 1f).apply { bottomMargin = a.dp(8) })
        }
        return col
    }

    private fun buildRightStrip() {
        rightStrip.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12))
        rightStrip.setBackgroundColor(Palette.BG)
        listOf(speedTile, timeTile, distanceTile, pulseTile).forEach {
            rightStrip.addView(it.view, lp(MATCH, 0, 1f).apply { bottomMargin = a.dp(12) })
        }
    }

    private fun buildControlStrip() {
        controlStrip.setBackgroundColor(Palette.SURFACE)
        controlStrip.setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(16))
        val c = rt.controller
        fun ctl(text: String, size: Int = 28, stroke: Int? = null, dashed: Boolean = false, w: Int = 64, selectedBg: Int? = null, action: () -> Int): View =
            a.button(text, size, if (dashed) 0 else Palette.SURFACE_3, stroke = stroke, dashed = dashed, selectedBg = selectedBg) { limitAware(action()) }
                .also { motionControls += it; controlStrip.addView(it, lp(a.dp(w), a.dp(88)).apply { rightMargin = a.dp(8) }) }
        // Зліва нахил: ▼ / 3 % / ▲, «0» (пунктир) і пресети 3 6 9.
        ctl("▼") { c.inclineStep(-1) }
        controlStrip.addView(inclineValue, lp(a.dp(100), WRAP))
        ctl("▲") { c.inclineStep(1) }
        controlStrip.space(a.dp(16))
        inclinePresetViews[0] = ctl("0", stroke = Palette.INCLINE, dashed = true, selectedBg = Palette.INCLINE) {
            presetTap(inclineHighlight, 0, rt.telemetry.inclinePercent) { c.inclineZero() }
        }.apply { contentDescription = "Нахил 0" }
        ConsoleController.INCLINE_PRESETS.forEach { p ->
            inclinePresetViews[p] = ctl(p.toString(), selectedBg = Palette.INCLINE) {
                presetTap(inclineHighlight, p, rt.telemetry.inclinePercent) { c.inclinePreset(p) }
            }.apply { contentDescription = "Нахил $p %" }
        }
        controlStrip.fill()
        // Посередині Пауза (за прапорцем) і Стоп — по 200 px.
        pauseButton = a.button("Пауза", 30, Palette.SURFACE_3) { /* PAUSE (3) не перевірено — кнопка прихована прапорцем */ }
        controlStrip.addView(pauseButton, lp(a.dp(200), a.dp(88)).apply { rightMargin = a.dp(16) })
        val stop = a.button("Стоп", 34, Palette.DANGER) {}.apply {
            onHumanTap { tap -> Results.toast(a, rt.stop(tap)) } // STOP-ALLOWED: кнопка «Стоп» нижньої смуги
        }
        controlStrip.addView(stop, lp(a.dp(200), a.dp(88)))
        controlStrip.fill()
        // Справа швидкість: пресети 4 5 6 8 10 і − / 6,0 / +.
        ConsoleController.SPEED_PRESETS.forEach { p ->
            speedPresetViews[p] = ctl((p / 10).toString(), selectedBg = Palette.SPEED) {
                presetTap(speedHighlight, p, rt.telemetry.speedTenthsKmh) { c.speedPreset(p) }
            }.apply { contentDescription = "Швидкість ${p / 10} км/год" }
        }
        controlStrip.space(a.dp(16))
        ctl("−", 32) { c.speedStep(-ConsoleController.SPEED_STEP) }
        controlStrip.addView(speedValue, lp(a.dp(110), WRAP))
        ctl("+", 32) { c.speedStep(ConsoleController.SPEED_STEP) }
    }

    /** Пресет: «в дорозі» одразу (оптимістична підсвітка), помилка — назад до кадру. */
    private fun presetTap(h: io.github.lakie.treadmill.console.PresetHighlight, value: Int, frameValue: Int, command: () -> Int): Int {
        h.onTap(value, frameValue)
        val code = command()
        if (code != io.github.lakie.treadmill.api.TreadmillApi.RESULT_OK) h.onError()
        renderPresets(rt.telemetry)
        return code
    }

    /** Обрив зв'язку — підсвітка лишається (приглушена разом зі смугою). Решта — за кадром доріжки. */
    private fun renderPresets(t: io.github.lakie.treadmill.console.Telemetry) {
        if (t.link != io.github.lakie.treadmill.console.LinkStatus.CONNECTED) return
        val speed = speedHighlight.selected(t.belt, t.speedTenthsKmh)
        val incline = inclineHighlight.selected(t.belt, t.inclinePercent)
        speedPresetViews.forEach { (k, v) -> (k == speed).let { if (v.isSelected != it) v.isSelected = it } }
        inclinePresetViews.forEach { (k, v) -> (k == incline).let { if (v.isSelected != it) v.isSelected = it } }
    }

    /** Відмова через ліміт профілю — з числом і назвою профілю: людина бачить, чому дотик нічого не змінив. */
    private fun limitAware(code: Int) {
        if (code != io.github.lakie.treadmill.api.TreadmillApi.RESULT_PROFILE_LIMIT) return Results.toast(a, code)
        val p = rt.profile()
        val parts = listOfNotNull(
            p.maxInclinePercent?.let { "нахил — $it %" },
            p.maxSpeedTenthsKmh?.let { "швидкість — ${Format.speed(it)} км/год" },
        )
        Results.message(a, "Ліміт профілю «${p.name}»: ${parts.joinToString(", ")}. Змінити — Налаштування › Профілі")
    }

    fun render() {
        val t = rt.telemetry
        val screen = rt.machine.screen()
        val profile = rt.profile()

        // Статус-бар
        // Аватар — новий Drawable, тож лише коли профіль змінився (інакше relayout на кожен кадр).
        if (profile != shownProfile) {
            shownProfile = profile
            profileChip.text = profile.name
            profileChip.setCompoundDrawablesWithIntrinsicBounds(Avatar(a, profile), null, null, null)
        }
        if (ClockWatch.isValid) {
            clock.text = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date())
            clock.contentDescription = null
        } else {
            if (clock.contentDescription != NO_NETWORK_TIME) {
                // Підказка поруч, дрібніше й тьмяніше: «--:--  Немає часу з мережі».
                val t = android.text.SpannableString("--:--  $NO_NETWORK_TIME")
                t.setSpan(android.text.style.RelativeSizeSpan(0.6f), 7, t.length, 0)
                t.setSpan(android.text.style.ForegroundColorSpan(Palette.TEXT_3), 7, t.length, 0)
                clock.text = t
                clock.contentDescription = NO_NETWORK_TIME
            }
        }
        val (linkText, linkColor) = when (t.link) {
            LinkStatus.CONNECTED -> "● Доріжка на зв'язку" to Palette.PRIMARY
            LinkStatus.STALE -> "● Зв'язок переривається" to Palette.WARN
            LinkStatus.LOST -> "● Немає зв'язку" to Palette.DANGER
        }
        linkPill.text = linkText
        linkPill.setTextColor(linkColor)
        pageTitle.text = TITLES[screen.page]

        // Сторінка
        // Старт руху полотна — клавіатура не має накривати «Стоп» нижньої панелі.
        val moving = t.belt == Belt.COUNTDOWN || t.belt == Belt.MOVING
        if (moving && !keyboardMoving) Keyboard.hide(a)
        keyboardMoving = moving
        if (shown != screen.page) {
            // Будь-яка зміна сторінки (дотик, «Додому», автоперехід на тренування) — без клавіатури.
            Keyboard.hide(a)
            shown?.let {
                pages[it]?.view?.visibility = View.GONE
                pages[it]?.onHide()
            }
            shown = screen.page
            pages[screen.page]?.let {
                it.view.visibility = View.VISIBLE
                it.onShow()
            }
        }
        nav.forEach { (p, b) ->
            val color = if (p == screen.page) Palette.TEXT else Palette.TEXT_2
            b.setTextColor(color)
            if (navIconColor[p] != color) {
                navIconColor[p] = color
                navIcons[p]?.setTint(color)
            }
            b.background = rounded(if (p == screen.page) Palette.SURFACE_3 else Palette.SURFACE, a.dp(12))
        }

        // Права і нижня смуги: під час тренування і на сторінці тренування.
        val active = t.belt == Belt.MOVING || t.belt == Belt.BRAKING || t.belt == Belt.COUNTDOWN
        val strips = active || screen.page == Page.WORKOUT
        rightStrip.visibility = if (strips) View.VISIBLE else View.GONE
        controlStrip.visibility = if (strips) View.VISIBLE else View.GONE
        footer.visibility = if (strips) View.GONE else View.VISIBLE
        pauseButton.visibility = if (rt.features.pauseEnabled) View.VISIBLE else View.GONE

        val stale = t.link != LinkStatus.CONNECTED
        val fade = if (stale) 0.4f else 1f
        speedTile.set(Format.speed(t.speedTenthsKmh), fade)
        timeTile.set(Format.duration(t.elapsedSeconds), fade)
        // «≈» — дистанцію рахує планшет (пульт R804 її не дає, docs/protocol/protocol.md).
        distanceTile.set(Format.distanceKm(t.distanceMeters, t.distanceEstimated), fade)
        val zone = HeartZones.zoneOf(t.heartRateBpm, profile.maxHeartRate)
        // Пульсометр (docs/dev/heart-rate.md): джерело, батарея, сигнал; поручні замість нього — з позначкою.
        val hrNote = HeartRateText.source(rt.state)
        val pulseNote = when {
            zone != null && hrNote != null -> "♥ зона ${zone.number} · $hrNote"
            zone != null -> "♥ зона ${zone.number} · ${zone.name}"
            hrNote != null -> hrNote
            else -> "Візьміться за ручки"
        }
        val hrFallback = HeartRateText.sensorConfigured(rt.state) && rt.state?.heartRateSource != TreadmillApi.HR_SOURCE_BLE
        pulseTile.set(Format.heartRate(t.heartRateBpm), fade, pulseNote, if (hrFallback) Palette.WARN else zone?.color ?: Palette.TEXT_3)
        inclineValue.text = "${t.inclinePercent} %"
        speedValue.text = Format.speed(t.speedTenthsKmh)
        val controls = t.link == LinkStatus.CONNECTED && t.belt == Belt.MOVING
        motionControls.forEach { it.setActive(controls) }
        renderPresets(t)

        staleBanner.visibility = if (screen.staleBanner) View.VISIBLE else View.GONE
        val source = t.automaticSource
        val program = rt.programs.status
        // Пауза програми видна й тоді, коли сервіс після рестарту ще не знає джерела (утримання).
        val programPaused = program.phase == ProgramPhase.PAUSED && t.belt == Belt.MOVING && !screen.staleBanner
        // Маршрут: на паузі лише нахил (дистанція й відео йдуть), «Продовжити» — той самий.
        val route = rt.routes.status
        val routePaused = route.phase == RoutePhase.PAUSED && t.belt == Belt.MOVING && !screen.staleBanner
        val paused = programPaused || routePaused || (source != null && t.automaticPaused && t.belt == Belt.MOVING && !screen.staleBanner)
        pausedBanner.visibility = if (paused) View.VISIBLE else View.GONE
        if (paused) {
            pausedText.text = when {
                programPaused -> program.message.orEmpty()
                routePaused -> route.message ?: "Маршрут на паузі після ручної зміни нахилу"
                else -> "${appLabel(source)} на паузі після ручної зміни"
            }
        }
        val routeFinished = route.phase == RoutePhase.FINISHED && t.belt == Belt.MOVING && !paused && !screen.staleBanner
        val finished = program.phase == ProgramPhase.FINISHED && t.belt == Belt.MOVING && !paused && !screen.staleBanner
        val interrupted = rt.interrupted.visible && !paused && !finished && !routeFinished && !screen.staleBanner
        val bannerText = when {
            finished -> program.message.orEmpty()
            routeFinished -> route.message.orEmpty()
            interrupted -> ProgramTrace.INTERRUPTED_MESSAGE
            else -> null
        }
        if (bannerText == null) dismissedBanner = null
        programBanner.visibility = if (bannerText != null && bannerText != dismissedBanner) View.VISIBLE else View.GONE
        if (bannerText != null) {
            programBanner.text = bannerText
            // Перервано — попередження (жовтий), не повідомлення про успіх.
            programBanner.background = rounded(if (interrupted) Palette.WARN else Palette.PRIMARY, a.dp(12))
            programBanner.setTextColor(if (interrupted) Palette.ON_WARN else Palette.ON_PRIMARY)
        }

        layers.render(screen, t)
        // Сторінка — після шарів: стрім компаньйона бачить, чи є шар поверх.
        pages[screen.page]?.render()
    }

    fun appLabel(pkg: String?): String {
        if (pkg == null) return ""
        if (pkg == "program") return "Програма"
        return try {
            val pm = a.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    /** Шар стану доріжки зараз на екрані (зокрема «Ключ вийнято») — стрім компаньйона ховається. */
    fun isLayerShown(): Boolean = layers.anyVisible()

    private companion object {
        const val NO_NETWORK_TIME = "Немає часу з мережі"

        val TITLES = mapOf(
            Page.HOME to "",
            Page.WORKOUT to "Тренування",
            Page.MEDIA to "Медіа",
            Page.HISTORY to "Історія",
            Page.PROFILES to "Хто тренується?",
            Page.SETTINGS to "Налаштування",
            Page.ALL_APPS to "Усі застосунки",
            Page.PROGRAMS to "Програми",
        )
    }
}

/** Плитка правої смуги: підпис, число 64, одиниця. */
class Tile(a: Activity, title: String, unit: String, valueColor: Int) {
    val view: LinearLayout = a.vertical(Gravity.CENTER_VERTICAL).apply {
        background = rounded(Palette.SURFACE, a.dp(20))
        setPadding(a.dp(20), a.dp(8), a.dp(12), a.dp(8))
    }
    private val value = a.label("—", 64, valueColor, bold = true)
    private val note = a.label(unit, 20, Palette.TEXT_3)

    init {
        view.addView(a.label(title, 22, Palette.TEXT_2))
        view.addView(value)
        view.addView(note)
    }

    fun set(v: String, alpha: Float, noteText: String? = null, noteColor: Int = Palette.TEXT_3) {
        value.text = v
        // Час після години — 50 px (г:мм:сс не влазить у 232).
        value.textSize = if (v.length > 5) 50f else 64f
        value.alpha = alpha
        if (noteText != null) {
            note.text = noteText
            note.setTextColor(noteColor)
        }
    }
}

/** Аватар-літера кольору профілю. */
class Avatar(a: Activity, profile: io.github.lakie.treadmill.console.Profile, sizeDp: Int = 44) : GradientDrawable() {
    private val letter = profile.initial
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.BG
        textAlign = android.graphics.Paint.Align.CENTER
        textSize = a.dp(sizeDp) * 0.5f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    init {
        setShape(OVAL)
        setColor(if (profile.isGuest) Palette.TEXT_3 else Palette.PROFILE[profile.colorIndex.mod(Palette.PROFILE.size)])
        setSize(a.dp(sizeDp), a.dp(sizeDp))
    }

    override fun draw(canvas: android.graphics.Canvas) {
        super.draw(canvas)
        val b = bounds
        canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() - (paint.descent() + paint.ascent()) / 2, paint)
    }
}
