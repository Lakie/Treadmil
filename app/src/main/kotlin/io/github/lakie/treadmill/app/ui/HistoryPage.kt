package io.github.lakie.treadmill.app.ui

import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import io.github.lakie.treadmill.app.export.StoragePermission
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.HistoryEntry
import io.github.lakie.treadmill.console.WorkoutSummary
import io.github.lakie.treadmill.console.library.PlanCatalog
import io.github.lakie.treadmill.console.library.WorkoutCatalog
import io.github.lakie.treadmill.export.ExportFormat
import io.github.lakie.treadmill.export.SinkResult
import io.github.lakie.treadmill.garmin.GarminOutboxStore
import io.github.lakie.treadmill.garmin.OutboxState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Історія (5.9), мінімум v1: ліворуч список тренувань поточного профілю, праворуч деталі —
 * час, км, ккал, графік, «Експорт» (TCX і CSV у Download/Treadmil), «Поділитися» (файл іншому
 * застосунку), «Видалити» з підтвердженням. Експорт і «Поділитися» — лише з дотику людини.
 * Якщо профіль під'єднано до Garmin — статус вивантаження і «Надіслати в Garmin» (ручний повтор).
 */
class HistoryPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.horizontal(Gravity.NO_GRAVITY).apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val list = a.vertical()
    private val details = a.vertical().apply {
        background = rounded(Palette.SURFACE, a.dp(20))
        setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24))
    }
    private val title = a.label("", 32, Palette.TEXT, bold = true)
    private val stats = a.label("", 28, Palette.TEXT_2)
    /** Тренування бібліотеки: назва, варіант (оригінал/адаптовано), стан, відмінність від плану, план. */
    private val programInfo = a.label("", 22, Palette.TEXT_2)
    private val graph = GraphView(a)
    private val delete = a.button("Видалити", 24, Palette.DANGER_BG, Palette.DANGER) { confirmDelete() }
    private val export = a.button("Експорт", 24) { exportSelected() }
    private val share = a.button("Поділитися", 24) { chooseShareFormat() }
    private val garminStatus = a.label("", 22, Palette.TEXT_3)
    private val garminSend = a.button("Надіслати в Garmin", 24) { sendToGarmin() }
    private val empty = a.label("Тут з'являться ваші тренування. Почніть перше — кнопка «Старт» на головному екрані.", 28, Palette.TEXT_3).apply {
        gravity = Gravity.CENTER
    }
    private var selected: HistoryEntry? = null
    private val dateFormat = SimpleDateFormat("d MMMM, HH:mm", Locale.forLanguageTag("uk"))
    private val dayFormat = SimpleDateFormat("d MMMM", Locale.forLanguageTag("uk"))

    init {
        val scroll = ScrollView(a)
        scroll.addView(list)
        view.addView(scroll, lp(0, MATCH, 1f))
        view.space(a.dp(24))
        details.addView(title)
        details.addView(stats, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        details.addView(programInfo, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        details.addView(graph, lp(MATCH, 0, 1f).apply { topMargin = a.dp(24); bottomMargin = a.dp(24) })
        val actions = a.horizontal()
        actions.addView(export, lp(WRAP, a.dp(72)))
        actions.space(a.dp(16))
        actions.addView(share, lp(WRAP, a.dp(72)))
        actions.space(a.dp(16))
        actions.addView(garminSend, lp(WRAP, a.dp(72)))
        actions.fill()
        actions.addView(delete, lp(WRAP, a.dp(72)))
        details.addView(garminStatus, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
        details.addView(actions)
        view.addView(details, lp(0, MATCH, 2f))
        view.addView(empty, lp(0, MATCH, 3f))
    }

    override fun onShow() {
        val p = rt.profile()
        val entries = if (p.isGuest) emptyList() else rt.history.list(p.id)
        list.removeAllViews()
        empty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        details.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        list.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        if (p.isGuest) empty.text = "Гість — без історії. Оберіть профіль у статус-барі."
        val km = entries.sumOf { it.summary.distanceMeters }
        if (entries.isNotEmpty()) list.addView(a.label("${entries.size} тренувань · ${Format.distanceKm(km)} км", 24, Palette.TEXT_3), lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
        entries.forEach { e ->
            val s = e.summary
            val b = a.button(
                "${date(s)}\n${Format.duration(s.durationSeconds)} · ${Format.distanceKm(s.distanceMeters)} км",
                24, Palette.SURFACE_2, radiusDp = 16,
            ) { select(e.id) }.apply {
                gravity = Gravity.CENTER_VERTICAL
                setLineSpacing(0f, 1.2f)
                setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(12))
            }
            list.addView(b, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
        }
        entries.firstOrNull()?.let { select(it.id) }
    }

    private fun select(id: Long) {
        val e = rt.history.get(id) ?: return
        selected = e
        val s = e.summary
        title.text = date(s)
        stats.text = listOfNotNull(
            Format.duration(s.durationSeconds),
            "${Format.distanceKm(s.distanceMeters, s.distanceEstimated)} км",
            "${s.caloriesKcal} ккал",
            "сер. ${Format.speed(s.avgSpeedTenthsKmh)} км/год",
            s.avgHeartRateBpm?.let { "пульс $it" },
            "набір ${s.elevationGainMeters} м",
            if (s.endedByKey) "зупинено ключем" else null,
            if (s.distanceQuestionable) "дистанція під питанням" else null,
        ).joinToString(" · ")
        val run = try {
            rt.workouts.library.result(id)
        } catch (_: RuntimeException) {
            null
        }
        programInfo.text = run?.let { r ->
            val name = WorkoutCatalog.byId(r.workoutId)?.nameUk ?: r.workoutId
            val plan = r.plan?.let { ref -> PlanCatalog.byId(ref.planId)?.let { p -> " · План ${p.letter}, етап ${p.track(ref.trackId).stages.getOrNull(ref.stageIndex)?.code}" } }.orEmpty()
            val feedback = r.feedback?.let { " · «${it.uk}»" }.orEmpty()
            "«$name» · ${r.variant.uk} · ${r.status.uk}$plan$feedback" + if (r.deviation.isNotEmpty()) "\nВідмінність від плану: ${r.deviation}" else ""
        }.orEmpty()
        // Ghost Runner: «з привидом (тренування від <дата>)» і результат порівняння.
        val ghostMark = rt.ghost.meta(id)?.let { m -> io.github.lakie.treadmill.console.ghost.GhostText.historyMark(m, GhostChooser::date) }
        if (ghostMark != null) programInfo.text = listOf(programInfo.text.toString(), ghostMark).filter { it.isNotEmpty() }.joinToString("\n")
        // Віртуальний маршрут: назва, дистанція маршруту, підйом, частка обрізаного нахилу.
        val routeMark = rt.routes.record(id)?.let { r ->
            "${r.label.replaceFirstChar { it.uppercase() }} · ${Format.distanceKm(r.routeMeters)} з ${Format.distanceKm(r.totalMeters)} км · ↑ ${r.ascentMeters} м" +
                (if (r.clippedPercent > 0) " · нахил обрізано лімітом на ${r.clippedPercent} %" else "")
        }
        if (routeMark != null) programInfo.text = listOf(routeMark, programInfo.text.toString()).filter { it.isNotEmpty() }.joinToString("\n")
        programInfo.visibility = if (programInfo.text.isEmpty()) View.GONE else View.VISIBLE
        graph.setSamples(s.samples, force = true)
        renderGarmin()
    }

    private var garminVersion = -1

    override fun render() {
        if (selected != null && rt.garmin.version != garminVersion) renderGarmin()
    }

    private fun renderGarmin() {
        garminVersion = rt.garmin.version
        val e = selected
        val linked = e != null && rt.garmin.isLinked(e.profileId)
        garminSend.visibility = if (linked) View.VISIBLE else View.GONE
        garminStatus.visibility = if (linked) View.VISIBLE else View.GONE
        if (!linked || e == null) return
        val item = rt.garmin.itemFor(e.id)
        val text = when (item?.state) {
            null -> if (!e.summary.timeKnown) "Garmin: чекає на час з мережі" else if (e.summary.distanceQuestionable) "Garmin: не надсилалось — дистанція під питанням, лише вручну" else "Garmin: не надсилалось"
            OutboxState.SENT -> "Garmin: надіслано"
            OutboxState.PENDING -> if (item.failures == 0) "Garmin: очікує" else "Garmin: очікує (повтор; ${item.error ?: "помилка"})"
            OutboxState.NEEDS_RELINK -> if (item.error == GarminOutboxStore.HELD_ERROR) {
                "Garmin: чекає — акаунт не підтверджено (сторінка Garmin › «Надіслати всі невдалі»)"
            } else {
                "Garmin: помилка — потрібно під'єднати Garmin знову"
            }
            OutboxState.REJECTED -> "Garmin: помилка — ${item.error ?: "Garmin відхилив файл"}"
            OutboxState.PAUSED -> "Garmin: на паузі"
        }
        if (garminStatus.text.toString() != text) garminStatus.text = text
        garminStatus.setTextColor(
            when (item?.state) {
                OutboxState.SENT -> Palette.PRIMARY
                OutboxState.NEEDS_RELINK, OutboxState.REJECTED -> Palette.WARN
                else -> Palette.TEXT_3
            },
        )
    }

    /** «Надіслати в Garmin» — лише дотик людини; Garmin сам відповість «вже є», якщо надіслано. */
    private fun sendToGarmin() {
        val e = selected ?: return
        if (rt.garmin.resend(e.id, e.profileId)) {
            toast("Тренування в черзі Garmin — піде, коли буде мережа і полотно стоятиме")
        } else {
            toast("Профіль не під'єднано до Garmin: Налаштування › Профілі")
        }
        renderGarmin()
    }

    /** Дозвіл на сховище просимо тут — за дотиком «Експорт», не раніше. */
    private fun exportSelected() {
        val id = selected?.id ?: return
        StoragePermission.request(a) { granted ->
            if (!granted) {
                toast("Без дозволу на сховище файл не зберегти. Дозвіл: Налаштування Android › Застосунки › Treadmill › Дозволи.")
                return@request
            }
            export.isEnabled = false
            rt.exports.toDownloads(id) { r ->
                export.isEnabled = true
                toast(
                    when (r) {
                        is SinkResult.Done -> "Збережено: ${r.location}"
                        is SinkResult.NeedsUser -> "Потрібен дозвіл: ${r.reason}"
                        is SinkResult.Retry -> "Не вдалося зберегти: ${r.reason}. Спробуйте ще раз."
                        is SinkResult.Failed -> "Не вдалося зберегти: ${r.reason}"
                    },
                )
            }
        }
    }

    /** Годинник R804 без RTC не мав часу з мережі (docs/dev/clock.md): дату 2011 року не показуємо. */
    private fun date(s: WorkoutSummary): String = if (s.timeKnown) dateFormat.format(Date(s.startedAtMillis)) else "Час невідомий"

    private fun chooseShareFormat() {
        val id = selected?.id ?: return
        // Без часу з мережі TCX не робимо (docs/dev/clock.md): лише CSV.
        val formats = if (selected?.summary?.timeKnown == false) listOf(ExportFormat.CSV) else ExportFormat.entries
        AlertDialog.Builder(a)
            .setTitle("Поділитися тренуванням")
            .setItems(formats.map { if (it == ExportFormat.TCX) "TCX — Strava, Garmin, інші сервіси" else "CSV — таблиця" }.toTypedArray()) { _, which ->
                rt.exports.share(a, id, formats[which]) { toast(it) }
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun toast(text: String) {
        Toast.makeText(a, text, Toast.LENGTH_LONG).show()
    }

    private fun confirmDelete() {
        val e = selected ?: return
        AlertDialog.Builder(a)
            .setMessage("Видалити тренування ${if (e.summary.timeKnown) "за " + dayFormat.format(Date(e.summary.startedAtMillis)) else "(час невідомий)"}? Дію не можна скасувати.")
            .setPositiveButton("Видалити") { _, _ ->
                rt.history.delete(e.id)
                selected = null
                onShow()
            }
            .setNegativeButton("Залишити", null)
            .show()
    }
}
