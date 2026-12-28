package io.github.lakie.treadmill.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.widget.TextView
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.ghost.GhostCandidate
import io.github.lakie.treadmill.console.ghost.GhostPicker
import io.github.lakie.treadmill.console.ghost.GhostStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Смужка прогресу з двома позначками: ти (зелена) і привид (сіра). Лише малює —
 * `docs/dev/ghost-runner.md`.
 */
class GhostBar(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var status: GhostStatus? = null

    fun set(s: GhostStatus?) {
        if (s == status) return
        status = s
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = status ?: return
        val h = height.toFloat()
        val r = h / 2
        val track = h / 3
        rect.set(r, (h - track) / 2, width - r, (h + track) / 2)
        paint.color = Palette.SURFACE_3
        canvas.drawRoundRect(rect, track / 2, track / 2, paint)
        val span = width - 2 * r
        val scale = s.scaleMeters.coerceAtLeast(1).toFloat()
        paint.color = Palette.TEXT_3
        canvas.drawCircle(r + span * (s.ghostMeters / scale).coerceIn(0f, 1f), h / 2, r * 0.8f, paint)
        paint.color = Palette.PRIMARY
        canvas.drawCircle(r + span * (s.ownMeters / scale).coerceIn(0f, 1f), h / 2, r, paint)
    }
}

/** Вибір суперника перед стартом. Привид за замовчуванням вимкнено; лише відображення. */
object GhostChooser {
    private val day = SimpleDateFormat("dd.MM.yyyy", Locale.forLanguageTag("uk"))

    fun date(millis: Long): String = day.format(Date(millis))

    /** Текст кнопки: «Привид: вимкнено» / «Привид: найкраще 12.12.2026». */
    fun buttonText(rt: ConsoleRuntime): String = "Привид: " + (rt.ghost.choice?.label ?: "вимкнено")

    /** Діалог. [programId] — програма, яку зараз почнуть (null — вільний біг). */
    fun show(a: Activity, rt: ConsoleRuntime, programId: String?, onChanged: () -> Unit) {
        val pid = rt.profile().id
        val all = rt.ghost.candidates(pid)
        val items = ArrayList<Pair<String, () -> Boolean>>()
        items += "Без привида" to { rt.ghost.clear(); true }
        if (programId != null && GhostPicker.shouldOffer(all, programId)) {
            GhostPicker.bestOf(all, programId)?.let { c -> items += "Найкраще проходження (${date(c.startedAtMillis)})" to { rt.ghost.choose(c, "найкраще ${date(c.startedAtMillis)}") } }
            GhostPicker.lastOf(all, programId)?.let { c -> items += "Останнє проходження (${date(c.startedAtMillis)})" to { rt.ghost.choose(c, "останнє ${date(c.startedAtMillis)}") } }
        }
        for (km in DISTANCES_KM) {
            items += "На дистанцію $km км — мій найкращий час" to { rt.ghost.chooseBestForDistance(pid, km * 1000, "найкращий на $km км") }
        }
        if (all.isNotEmpty()) items += "Будь-яке тренування з історії…" to { pickAny(a, rt, all, onChanged); true }
        AlertDialog.Builder(a)
            .setTitle("Суперник — ти сам")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                if (!items[which].second()) Results.message(a, "Немає тренування з дистанцією по секундах для цього вибору")
                onChanged()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun pickAny(a: Activity, rt: ConsoleRuntime, all: List<GhostCandidate>, onChanged: () -> Unit) {
        val sorts = GhostPicker.SortBy.entries
        AlertDialog.Builder(a)
            .setTitle("Сортувати")
            .setItems(arrayOf("За датою", "За дистанцією", "За часом")) { _, which ->
                val list = GhostPicker.sorted(all, sorts[which]).take(50)
                AlertDialog.Builder(a)
                    .setTitle("Тренування-привид")
                    .setItems(list.map { "${date(it.startedAtMillis)} · ${Format.distanceKm(it.distanceMeters)} км · ${Format.duration(it.durationSeconds)}" }.toTypedArray()) { _, i ->
                        val c = list[i]
                        if (!rt.ghost.choose(c, date(c.startedAtMillis))) Results.message(a, "У цьому тренуванні немає дистанції по секундах")
                        onChanged()
                    }
                    .setNegativeButton("Скасувати", null)
                    .show()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    /** Кнопка вибору; оновлює власний текст. */
    fun button(a: Activity, rt: ConsoleRuntime, programId: () -> String?): TextView {
        lateinit var b: TextView
        b = a.button(buttonText(rt), 24, Palette.SURFACE_3, radiusDp = 20) {
            show(a, rt, programId()) { b.text = buttonText(rt) }
        }
        return b
    }

    private val DISTANCES_KM = listOf(1, 3, 5, 10)
}
