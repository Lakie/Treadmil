package io.github.lakie.treadmill.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.Gravity
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.console.ProgramChoice
import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.library.LibraryRun
import io.github.lakie.treadmill.console.library.Resolution
import io.github.lakie.treadmill.console.library.WorkoutResolver

/**
 * «Старт», коли на «Програми» вибрано програму, але її не запущено (UX-баг 1157: людина «обрала
 * Ходьбу» і натиснула великий «Старт» — поїхала без програми). Замість START — вибір:
 * - «▶ Почати «Ходьба»» — той самий шлях, що «Підтвердити й почати»: для бібліотеки показано
 *   швидкості, з якими піде програма; не задано якоїсь — відкриваємо картку, нічого не шлемо;
 * - «Вільний старт» — як раніше, без програми (вибір знімається);
 * - «Скасувати» — нічого.
 * Обидві дії, що шлють команду, — лише з дотику людини ([HumanTap], дотик крізь чуже вікно відкидається).
 */
object ProgramChoiceDialog {
    /** Чому програму зараз не почати (заздалегідь, текстом); null — можна. */
    fun blocker(rt: ConsoleRuntime): String? = when {
        rt.programs.status.active -> "Уже йде програма «${rt.programs.status.program?.name}»"
        rt.telemetry.belt == Belt.MOVING || rt.telemetry.belt == Belt.COUNTDOWN || rt.telemetry.belt == Belt.BRAKING -> "Полотно вже їде — програму можна почати після зупинки"
        else -> null
    }

    /** Рядок для людини: з якими швидкостями піде програма (бібліотека) чи її опис (вбудована). */
    fun details(rt: ConsoleRuntime, c: ProgramChoice): String = when (c) {
        is ProgramChoice.Classic -> c.program.description
        is ProgramChoice.Library -> {
            val speeds = rt.workouts.library.settings(rt.profile().id).speeds
            val refs = WorkoutResolver.refsFor(c.workout, c.choice)
            val missing = refs.filter { speeds[it] == null }
            if (missing.isNotEmpty()) {
                "Спершу підтвердіть швидкості (${missing.joinToString { it.name }}) — «Почати» відкриє їх на картці."
            } else {
                "Ваші швидкості: " + refs.joinToString(" · ") { r -> "${r.name} ${Format.speed(speeds[r]!!)}" } +
                    " км/год. Змінити — на картці програми."
            }
        }
    }

    fun show(a: Activity, rt: ConsoleRuntime, shell: Shell) {
        val c = rt.programChoice ?: return
        if (a.isFinishing || a.isDestroyed) return
        val box = a.vertical().apply { setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(16)) }
        box.addView(a.label("Вибрано програму «${c.title}»", 30, Palette.TEXT, bold = true))
        box.addView(a.label(details(rt, c), 22, Palette.TEXT_2), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val blocked = blocker(rt)
        if (blocked != null) box.addView(a.label(blocked, 22, Palette.WARN), lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val dialog = AlertDialog.Builder(a).setView(box).create()
        val start = a.button("▶  Почати «${c.title}»", 30, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 24) {}.apply {
            alpha = if (blocked == null) 1f else 0.4f
            onHumanTap(filterObscured = true) { tap ->
                dialog.dismiss()
                startChosen(a, rt, shell, tap, c)
            }
        }
        box.addView(start, lp(MATCH, a.dp(96)).apply { topMargin = a.dp(20) })
        val row = a.horizontal()
        row.addView(
            a.button("Вільний старт", 26, Palette.SURFACE_3, radiusDp = 20) {}.apply {
                onHumanTap(filterObscured = true) {
                    dialog.dismiss()
                    rt.programChoice = null
                    Results.start(a, rt) { rt.controller.start() }
                }
            },
            lp(0, a.dp(80), 1f),
        )
        row.space(a.dp(16))
        row.addView(a.button("Скасувати", 26, Palette.SURFACE_2, radiusDp = 20) { dialog.dismiss() }, lp(0, a.dp(80), 1f))
        box.addView(row, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        box.addView(
            a.label("Вільний старт — без програми: швидкість і нахил керуєте ви.", 20, Palette.TEXT_3).apply { gravity = Gravity.CENTER },
            lp(MATCH, WRAP).apply { topMargin = a.dp(12) },
        )
        dialog.show()
    }

    /** «Почати «…»»: та сама перевірка й той самий старт, що на картці. Нічого не шле, якщо не можна. */
    fun startChosen(a: Activity, rt: ConsoleRuntime, shell: Shell, tap: HumanTap, c: ProgramChoice) {
        blocker(rt)?.let { return Results.message(a, it) }
        when (c) {
            is ProgramChoice.Classic -> Results.start(a, rt) { rt.startProgram(tap, c.program) }
            is ProgramChoice.Library -> {
                // Лише збережені (підтверджені) швидкості — приклади без підтвердження не беремо.
                val settings = rt.workouts.library.settings(rt.profile().id)
                when (val r = WorkoutResolver.resolve(c.workout, settings.speeds, rt.profiles.limits(), c.choice, settings.hrZone)) {
                    is Resolution.NeedsSpeeds -> {
                        (shell.page(Page.PROGRAMS) as? ProgramsPage)?.openConfirm(c)
                        shell.navigate(Page.PROGRAMS)
                    }
                    is Resolution.Ready -> Results.start(a, rt) { rt.startWorkout(tap, LibraryRun(r, c.plan)) }
                }
            }
        }
    }
}
