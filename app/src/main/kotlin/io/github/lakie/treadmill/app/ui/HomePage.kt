package io.github.lakie.treadmill.app.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.Greeting
import io.github.lakie.treadmill.console.LauncherTile
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.QuickStart
import java.util.Calendar

/**
 * Лаунчер (5.1): «Старт» — найбільша ціль, три швидкі старти, Програми й Історія; справа —
 * останнє тренування і сітка застосунків 3×2.
 */
class HomePage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.horizontal(Gravity.NO_GRAVITY).apply { setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24)) }
    private val greeting = a.label("", 40, Palette.TEXT, bold = true)
    private val start = a.button("▶  Старт", 56, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 28) { Results.start(a, rt) { rt.controller.start() } }
    private val startNote = a.label("", 24, Palette.WARN)
    private val quick = ArrayList<View>()
    private val lastWorkout = a.label("", 24, Palette.TEXT_2)

    init {
        val left = a.vertical()
        left.addView(greeting)
        left.space(a.dp(24))
        left.addView(start, lp(MATCH, a.dp(250)))
        left.addView(startNote, lp(MATCH, a.dp(40)).apply { topMargin = a.dp(8) })
        val q = a.horizontal(Gravity.NO_GRAVITY)
        QuickStart.DEFAULTS.forEachIndexed { i, s ->
            val b = a.button("${s.name}\n${Format.speed(s.speedTenthsKmh)} км/год · ${s.inclinePercent} %", 26, Palette.SURFACE_2, radiusDp = 20) {
                Results.start(a, rt) { rt.controller.start(s) }
            }.apply { setLineSpacing(0f, 1.2f) }
            quick += b
            q.addView(b, lp(0, a.dp(140), 1f).apply { if (i > 0) leftMargin = a.dp(16) })
        }
        left.addView(q, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        val more = a.horizontal(Gravity.NO_GRAVITY)
        more.addView(a.button("Програми · скоро", 26, Palette.SURFACE_2, Palette.TEXT_3, radiusDp = 20) {}.apply { setActive(false) }, lp(0, a.dp(100), 1f))
        more.space(a.dp(16))
        more.addView(a.button("Історія", 26, Palette.SURFACE_2, radiusDp = 20) { shell.navigate(Page.HISTORY) }, lp(0, a.dp(100), 1f))
        left.addView(more, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        view.addView(left, lp(0, MATCH, 3f))
        view.space(a.dp(32))

        val right = a.vertical()
        right.addView(a.label("Останнє тренування", 24, Palette.TEXT_3))
        right.addView(lastWorkout, lp(MATCH, WRAP).apply { topMargin = a.dp(8); bottomMargin = a.dp(24) })
        right.addView(a.label("Застосунки", 24, Palette.TEXT_3))
        right.addView(appGrid(Apps.tiles(a)), lp(MATCH, 0, 1f).apply { topMargin = a.dp(8) })
        view.addView(right, lp(0, MATCH, 2f))
    }

    private fun appGrid(tiles: List<LauncherTile>): View {
        val grid = a.vertical()
        tiles.chunked(3).forEach { row ->
            val r = a.horizontal(Gravity.NO_GRAVITY)
            row.forEachIndexed { i, t -> r.addView(appTile(t), lp(0, MATCH, 1f).apply { if (i > 0) leftMargin = a.dp(16) }) }
            repeat(3 - row.size) { r.addView(View(a), lp(0, MATCH, 1f).apply { leftMargin = a.dp(16) }) }
            grid.addView(r, lp(MATCH, 0, 1f).apply { bottomMargin = a.dp(16) })
        }
        return grid
    }

    fun appTile(t: LauncherTile): View {
        val text = if (t.note != null) "${t.label}\n${t.note}" else t.label
        val b: TextView = a.button(text, 26, Palette.SURFACE_2, radiusDp = 20) {
            if (t.isAllApps) shell.navigate(Page.ALL_APPS) else Apps.open(a, t)
        }
        if (t.note != null) {
            val s = android.text.SpannableString(text)
            s.setSpan(android.text.style.ForegroundColorSpan(Palette.WARN), t.label.length + 1, text.length, 0)
            s.setSpan(android.text.style.AbsoluteSizeSpan(20, true), t.label.length + 1, text.length, 0)
            b.text = s
        }
        return b
    }

    override fun render() {
        val t = rt.telemetry
        greeting.text = "${Greeting.forHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))}, ${rt.profile().name}"
        val canStart = t.link == LinkStatus.CONNECTED && t.belt == Belt.IDLE
        // Вигляд «неактивна», але дотик лишається: на нього людина бачить причину (Results.start).
        start.alpha = if (canStart) 1f else 0.4f
        quick.forEach { it.alpha = if (canStart) 1f else 0.4f }
        startNote.text = when {
            t.link != LinkStatus.CONNECTED -> "Немає зв'язку з доріжкою — стартуйте кнопкою ▶ на панелі"
            rt.machine.keyHint() -> "Вставте ключ безпеки"
            else -> ""
        }
    }

    override fun onShow() {
        val p = rt.profile()
        val last = if (p.isGuest) null else rt.history.list(p.id).firstOrNull()?.summary
        lastWorkout.text = last?.let {
            "${Format.duration(it.durationSeconds)} · ${Format.distanceKm(it.distanceMeters)} км · ${it.caloriesKcal} ккал"
        } ?: "Тут з'явиться ваше останнє тренування"
    }
}
