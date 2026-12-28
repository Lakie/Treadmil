package io.github.lakie.treadmill.app.ui

import android.widget.TextView
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import io.github.lakie.treadmill.app.panel.PanelService
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.HeartZones
import io.github.lakie.treadmill.console.Layer
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.Screen
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.WorkoutSummary
import io.github.lakie.treadmill.console.ghost.GhostText

/**
 * Шари стану доріжки поверх каркаса (специфікація 5.2–5.7). Їх показує стан доріжки, а не
 * дотики: відлік, гальмування, підсумок, «Ключ вийнято», «Немає зв'язку» (поза тренуванням).
 * Усі шари перехоплюють дотики (нічого під ними випадково не натиснеш).
 */
class Layers(private val shell: Shell) {
    private val a = shell.activity
    private val rt = shell.rt

    private val countdown = layer(0xCC000000.toInt())
    private val countdownDigit = a.label("3", 340, Palette.SPEED, bold = true).apply { gravity = Gravity.CENTER }
    private val countdownHint = a.label("", 26, Palette.TEXT_2).apply { gravity = Gravity.CENTER }
    private val externalBanner = a.horizontal(Gravity.CENTER)
    private val externalText = a.label("", 28, Palette.ON_WARN, bold = true)
    private val whoRuns = a.horizontal(Gravity.CENTER)
    private var whoKey = ""

    private val braking = layer(Palette.BG)
    private val brakingSpeed = a.label("0,0", 300, Palette.SPEED, bold = true).apply { gravity = Gravity.CENTER }
    private val brakingBar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }

    private val summary = layer(Palette.BG)
    private val summaryTitle = a.label("Тренування завершено", 40, Palette.TEXT, bold = true)
    private val summarySaved = a.label("", 26, Palette.PRIMARY)

    /** Ghost Runner: «Ти випередив себе на …» і розбивка по км; без привида — сховано. */
    private val summaryGhost = a.label("", 26, Palette.PRIMARY)
    private val summaryTiles = a.horizontal(Gravity.NO_GRAVITY)
    private val summaryGraph = GraphView(a)
    private val summaryZones = a.horizontal(Gravity.NO_GRAVITY)
    private val returnButton = a.button("", 26) { returnToApp() }
    private var shownSummary: WorkoutSummary? = null

    private val keyOut = layer(Palette.DANGER_BG)
    private val keyOutSaved = a.label("", 28, Palette.TEXT_2).apply { gravity = Gravity.CENTER }

    private val noLink = layer(Palette.BG)
    private val emulatorKeyIn = a.button("Емулятор: ключ вставити", 24, Palette.SURFACE) {
        Results.toast(a, rt.emulatorKey(TreadmillApi.KEY_INSERT))
    }
    private var noLinkDismissed = false

    init {
        buildCountdown()
        buildBraking()
        buildSummary()
        buildKeyOut()
        buildNoLink()
    }

    fun attach(root: FrameLayout) {
        listOf(countdown, braking, summary, noLink, keyOut).forEach { root.addView(it, flp(MATCH, MATCH)) }
    }

    private fun layer(bg: Int): FrameLayout = FrameLayout(a).apply {
        setBackgroundColor(bg)
        visibility = View.GONE
        isClickable = true // дотики не проходять під шар
    }

    private fun buildCountdown() {
        val col = a.vertical(Gravity.CENTER)
        externalBanner.background = rounded(Palette.WARN, a.dp(12))
        externalBanner.setPadding(a.dp(24), a.dp(8), a.dp(8), a.dp(8))
        externalBanner.addView(externalText)
        externalBanner.space(a.dp(24))
        externalBanner.addView(a.button("Скасувати", 26, Palette.ON_WARN, Palette.WARN) {}.apply {
            onHumanTap { tap -> Results.toast(a, rt.stop(tap)) } // STOP-ALLOWED: «Скасувати» в банері «Старт від …»
        })
        col.addView(externalBanner, lp(WRAP, WRAP).apply { bottomMargin = a.dp(24) })
        col.addView(a.label("Старт через", 36, Palette.TEXT_2))
        val ring = FrameLayout(a).apply { background = rounded(0, a.dp(240), Palette.SPEED, a.dp(8)) }
        ring.addView(countdownDigit, flp(MATCH, MATCH, Gravity.CENTER))
        col.addView(ring, lp(a.dp(480), a.dp(480)).apply { topMargin = a.dp(16); bottomMargin = a.dp(16) })
        col.addView(countdownHint)
        col.space(a.dp(24))
        val who = a.horizontal(Gravity.CENTER)
        who.addView(a.label("Хто біжить?", 26, Palette.TEXT_2))
        who.space(a.dp(16))
        who.addView(whoRuns)
        col.addView(who)
        col.space(a.dp(24))
        col.addView(a.button("Скасувати", 28, Palette.SURFACE_3) {}.apply {
            onHumanTap { tap -> Results.toast(a, rt.stop(tap)) } // STOP-ALLOWED: «Скасувати» на відліку
        }, lp(a.dp(320), a.dp(88)))
        centerTexts(col)
        countdown.addView(col, flp(MATCH, MATCH, Gravity.CENTER))
    }

    private fun buildBraking() {
        val col = a.vertical(Gravity.CENTER)
        col.addView(a.label("Зупиняємось…", 48, Palette.TEXT, bold = true))
        col.addView(brakingSpeed)
        col.addView(a.label("км/год", 28, Palette.TEXT_3))
        col.space(a.dp(32))
        col.addView(brakingBar, lp(a.dp(900), a.dp(24)))
        col.space(a.dp(32))
        col.addView(a.label("Тримайтеся за поручні, доки полотно не зупиниться.", 32, Palette.TEXT_2))
        centerTexts(col)
        braking.addView(col, flp(MATCH, MATCH, Gravity.CENTER))
    }

    private fun buildSummary() {
        val col = a.vertical().apply { setPadding(a.dp(48), a.dp(32), a.dp(48), a.dp(32)) }
        val head = a.horizontal()
        head.addView(summaryTitle)
        head.space(a.dp(24))
        head.addView(summarySaved)
        col.addView(head)
        col.addView(summaryGhost, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        col.space(a.dp(24))
        col.addView(summaryTiles, lp(MATCH, a.dp(150)))
        col.space(a.dp(24))
        val mid = a.horizontal(Gravity.NO_GRAVITY)
        mid.addView(summaryGraph.apply { background = rounded(Palette.SURFACE, a.dp(20)) }, lp(0, MATCH, 2f))
        mid.space(a.dp(24))
        summaryZones.orientation = LinearLayout.VERTICAL
        mid.addView(summaryZones, lp(0, MATCH, 1f))
        col.addView(mid, lp(MATCH, 0, 1f))
        col.space(a.dp(24))
        val actions = a.horizontal()
        actions.addView(a.label("Друге натискання ■ на панелі теж закриває підсумок.", 24, Palette.TEXT_3))
        actions.fill()
        actions.addView(returnButton, lp(WRAP, a.dp(88)).apply { rightMargin = a.dp(16) })
        actions.addView(a.button("Нове тренування", 28) { Results.start(a, rt) { rt.controller.start() } }, lp(WRAP, a.dp(88)).apply { rightMargin = a.dp(16) })
        actions.addView(a.button("Готово", 30, Palette.PRIMARY, Palette.ON_PRIMARY) { done() }, lp(a.dp(320), a.dp(88)))
        col.addView(actions)
        summary.addView(col, flp(MATCH, MATCH))
    }

    private fun buildKeyOut() {
        keyOut.foreground = rounded(0, 0, Palette.DANGER, a.dp(24))
        val col = a.vertical(Gravity.CENTER).apply { setPadding(a.dp(72), a.dp(48), a.dp(72), a.dp(48)) } // текст не під рамкою
        col.addView(centered(a.label("⚿", 160, Palette.DANGER)))
        col.addView(centered(a.label("Ключ безпеки вийнято", 64, Palette.TEXT, bold = true)))
        col.space(a.dp(24))
        col.addView(centered(a.label("Доріжку зупинено. Вставте ключ на місце, щоб почати знову.", 32, Palette.TEXT_2)))
        col.space(a.dp(16))
        col.addView(keyOutSaved)
        col.space(a.dp(48))
        col.addView(a.button("Ключ на місці", 30, Palette.SURFACE_3) {
            rt.machine.keyInPlace()
            shell.render()
        }, lp(a.dp(400), a.dp(96)))
        // Лише в режимі емулятора: «Діагностику» перекриває цей шар, а перевірці потрібно вставити ключ.
        col.space(a.dp(24))
        col.addView(emulatorKeyIn, lp(a.dp(400), a.dp(80)))
        keyOut.addView(col, flp(MATCH, MATCH, Gravity.CENTER))
    }

    private fun buildNoLink() {
        val col = a.vertical(Gravity.CENTER).apply { setPadding(a.dp(72), a.dp(48), a.dp(72), a.dp(48)) }
        col.addView(centered(a.label("Немає зв'язку з доріжкою", 56, Palette.TEXT, bold = true)))
        col.space(a.dp(24))
        col.addView(centered(a.label("Кнопки на панелі доріжки працюють як завжди — можна йти чи бігти.", 30, Palette.TEXT_2)))
        col.space(a.dp(16))
        col.addView(centered(a.label("Пробуємо з'єднатися знову…", 26, Palette.TEXT_3)))
        col.space(a.dp(48))
        val row = a.horizontal(Gravity.CENTER)
        row.addView(a.button("Застосунки", 28) {
            noLinkDismissed = true
            shell.navigate(Page.ALL_APPS)
        }, lp(a.dp(320), a.dp(88)).apply { rightMargin = a.dp(24) })
        row.addView(a.button("Налаштування", 28) {
            noLinkDismissed = true
            shell.navigate(Page.SETTINGS)
        }, lp(a.dp(320), a.dp(88)))
        col.addView(row)
        noLink.addView(col, flp(MATCH, MATCH, Gravity.CENTER))
    }

    fun render(screen: Screen, t: Telemetry) {
        if (screen.layer != Layer.NO_LINK) noLinkDismissed = false
        show(countdown, screen.layer == Layer.COUNTDOWN)
        show(braking, screen.layer == Layer.BRAKING)
        show(summary, screen.layer == Layer.SUMMARY)
        show(keyOut, screen.layer == Layer.KEY_OUT)
        emulatorKeyIn.visibility = if (rt.state?.transportMode == TreadmillApi.MODE_EMULATOR) View.VISIBLE else View.GONE
        show(noLink, screen.layer == Layer.NO_LINK && !noLinkDismissed)
        when (screen.layer) {
            Layer.COUNTDOWN -> renderCountdown(screen, t)
            Layer.BRAKING -> {
                brakingSpeed.text = Format.speed(t.speedTenthsKmh)
                val from = screen.brakingFromTenthsKmh.coerceAtLeast(1)
                brakingBar.progress = (1000 - t.speedTenthsKmh * 1000 / from).coerceIn(0, 1000)
            }
            Layer.SUMMARY -> screen.summary?.let(::renderSummary)
            Layer.KEY_OUT -> keyOutSaved.text = screen.keyOutSummary?.let {
                "Тренування збережено: ${Format.duration(it.durationSeconds)} · ${Format.distanceKm(it.distanceMeters, it.distanceEstimated)} км"
            } ?: ""
            else -> Unit
        }
    }

    private fun centered(v: TextView): TextView = v.apply { gravity = Gravity.CENTER }

    /**
     * Підписи у вертикальній колонці без явних параметрів розтягуються на всю ширину
     * (типові параметри LinearLayout), і текст лягав до лівого краю (R804, r01/r03) — центруємо.
     */
    private fun centerTexts(v: View) {
        if (v is TextView) v.gravity = Gravity.CENTER
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) centerTexts(v.getChildAt(i))
    }

    fun anyVisible(): Boolean = listOf(countdown, braking, summary, keyOut, noLink).any { it.visibility == View.VISIBLE }

    private fun show(v: View, visible: Boolean) {
        v.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun renderCountdown(screen: Screen, t: Telemetry) {
        countdownDigit.text = t.countdownDigit?.toString() ?: ""
        val ext = screen.externalStartBy
        externalBanner.visibility = if (ext != null) View.VISIBLE else View.GONE
        if (ext != null) externalText.text = "Старт від ${shell.appLabel(ext)}"
        val program = rt.programs.status
        // Програма сама задає швидкість після відліку: підказка «задайте швидкість» тут хибна.
        countdownHint.text = if (program.active && program.program != null) {
            "Програма «${program.program!!.name}» — перший сегмент ${io.github.lakie.treadmill.console.Format.speed(program.targetSpeedTenthsKmh)} км/год"
        } else {
            "Полотно рушить повільно — 0,3 км/год. Далі задайте швидкість."
        }
        // «Хто біжить?» — чіпи профілів, обраний — поточний; старт не блокується.
        val current = rt.profile()
        val all = (rt.profiles.profiles() + io.github.lakie.treadmill.console.Profile.GUEST).take(6)
        val key = all.joinToString { "${it.id}:${it.name}" } + "|" + current.id
        if (key == whoKey) return
        whoKey = key
        whoRuns.removeAllViews()
        all.forEach { p ->
            val selected = p.id == current.id
            whoRuns.addView(
                a.button(p.name, 24, if (selected) Palette.SURFACE_3 else Palette.SURFACE, if (selected) Palette.TEXT else Palette.TEXT_2, radiusDp = 32,
                    stroke = if (selected) Palette.SPEED else null) {
                    rt.selectProfile(p.id)
                    shell.render()
                },
                lp(WRAP, a.dp(64)).apply { rightMargin = a.dp(12) },
            )
        }
    }

    private fun renderSummary(s: WorkoutSummary) {
        if (shownSummary === s) return
        shownSummary = s
        val profile = rt.profile()
        summarySaved.text = when {
            profile.isGuest -> "Гість — тренування не зберігається"
            !s.worthSaving -> "Коротке тренування — не зберігаємо"
            else -> "✓ Збережено в історії"
        }
        summarySaved.setTextColor(if (!profile.isGuest && s.worthSaving) Palette.PRIMARY else Palette.TEXT_3)
        val ghost = rt.ghost.lastResult
        summaryGhost.visibility = if (ghost != null) View.VISIBLE else View.GONE
        if (ghost != null) {
            val c = ghost.comparison
            summaryGhost.text = (listOf(GhostText.summary(c)) + GhostText.splits(c)).joinToString("   ·   ")
            summaryGhost.setTextColor(if (c.deltaSeconds > 0 || (c.deltaSeconds == 0 && c.deltaMeters > 0)) Palette.PRIMARY else Palette.TEXT_2)
        }
        summaryTiles.removeAllViews()
        listOf(
            "Час" to Format.duration(s.durationSeconds),
            "Дистанція" to "${Format.distanceKm(s.distanceMeters, s.distanceEstimated)} км",
            "Калорії" to "${s.caloriesKcal} ккал",
            "Сер. швидкість" to "${Format.speed(s.avgSpeedTenthsKmh)} км/год",
            "Сер. пульс" to (s.avgHeartRateBpm?.toString() ?: "—"),
            "Набір висоти" to "${s.elevationGainMeters} м",
        ).forEach { (k, v) -> summaryTiles.addView(statTile(k, v), lp(0, MATCH, 1f).apply { rightMargin = a.dp(16) }) }
        summaryGraph.setSamples(s.samples, force = true)
        summaryZones.removeAllViews()
        summaryZones.addView(a.label("Час у зонах пульсу", 24, Palette.TEXT_2))
        HeartZones.ZONES.forEachIndexed { i, z ->
            val sec = s.zoneSeconds.getOrElse(i) { 0 }
            summaryZones.addView(a.label("● ${z.number} ${z.name} — ${Format.duration(sec)}", 24, z.color), lp(WRAP, WRAP).apply { topMargin = a.dp(12) })
        }
        val label = PanelService.State.lastLabel
        returnButton.visibility = if (label != null && PanelService.State.lastIntent != null) View.VISIBLE else View.GONE
        returnButton.text = "Повернутися до $label"
    }

    private fun statTile(title: String, value: String): View = a.vertical(Gravity.CENTER_VERTICAL).apply {
        background = rounded(Palette.SURFACE, a.dp(20))
        setPadding(a.dp(20), a.dp(8), a.dp(12), a.dp(8))
        addView(a.label(title, 22, Palette.TEXT_2))
        addView(a.label(value, 40, Palette.TEXT, bold = true))
    }

    private fun done() {
        rt.machine.dismissSummary()
        PanelService.State.lastLabel = null
        PanelService.State.lastIntent = null
        shell.render()
    }

    /** «Повернутися до …»: застосунок знову, поверх — панель зі «Старт». */
    private fun returnToApp() {
        val intent = PanelService.State.lastIntent ?: return
        val label = PanelService.State.lastLabel ?: return
        rt.machine.dismissSummary()
        shell.render()
        PanelService.externalOpened(a, label, intent)
        try {
            a.startActivity(intent)
        } catch (_: RuntimeException) {
            PanelService.externalClosed(a)
        }
    }

}
