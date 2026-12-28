package io.github.lakie.treadmill.app.update

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.app.ui.MATCH
import io.github.lakie.treadmill.app.ui.Palette
import io.github.lakie.treadmill.app.ui.WRAP
import io.github.lakie.treadmill.app.ui.button
import io.github.lakie.treadmill.app.ui.dp
import io.github.lakie.treadmill.app.ui.horizontal
import io.github.lakie.treadmill.app.ui.label
import io.github.lakie.treadmill.app.ui.lp
import io.github.lakie.treadmill.app.ui.rounded
import io.github.lakie.treadmill.app.ui.vertical

/**
 * «Налаштування › Оновлення»: автооновлення агента (`docs/dev/auto-update.md`). Стан і зміни — через
 * `StatusProvider` агента (`call`, перевірка сертифіката); запити — у фоновому потоці.
 */
class AutoUpdateSettings(private val a: Activity, private val content: LinearLayout) {
    private val uri = Uri.parse("content://${BuildConfig.UPDATER_PACKAGE}.status")
    private val box = a.vertical()

    fun build() {
        content.addView(box, lp(MATCH, WRAP))
        box.addView(a.label("Автооновлення: перевіряємо стан агента…", 24, Palette.TEXT_3))
        call("status", null)
    }

    private fun call(method: String, extras: Bundle?) {
        Thread {
            val b = try {
                a.contentResolver.call(uri, method, null, extras)
            } catch (_: RuntimeException) {
                null
            }
            a.runOnUiThread { if (!a.isFinishing) render(b) }
        }.start()
    }

    private fun render(b: Bundle?) {
        box.removeAllViews()
        if (b == null) {
            text("Автооновлення: агент оновлень не відповідає (не встановлено або стара версія).", Palette.WARN)
            return
        }
        val owner = b.getBoolean("owner")
        text("Агент — власник пристрою: ${if (owner) "так" else "ні"}", if (owner) Palette.PRIMARY else Palette.TEXT_2)
        if (!owner) {
            text("Без режиму власника оновлення ставиться лише кнопкою в агенті (системне вікно підтвердження). Як увімкнути — docs/dev/auto-update.md.", Palette.TEXT_3, 22)
        }
        box.addView(Switch(a).apply {
            text = "Автооновлення вночі без підтвердження"
            textSize = 26f
            setTextColor(Palette.TEXT)
            isChecked = b.getBoolean("enabled")
            isEnabled = owner
            setOnCheckedChangeListener { _, on -> call("set", Bundle().apply { putBoolean("enabled", on) }) }
        }, lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(8) })
        val start = b.getInt("windowStart")
        val end = b.getInt("windowEnd")
        val row = a.horizontal()
        row.addView(a.label("Вікно", 24, Palette.TEXT_2))
        val from = timeEdit(hm(start))
        val to = timeEdit(hm(end))
        row.addView(from, lp(a.dp(150), a.dp(72)).apply { leftMargin = a.dp(16) })
        row.addView(a.label("–", 26, Palette.TEXT_2), lp(WRAP, WRAP).apply { leftMargin = a.dp(8); rightMargin = a.dp(8) })
        row.addView(to, lp(a.dp(150), a.dp(72)))
        row.addView(a.button("Зберегти вікно", 24) {
            val s = parse(from.text.toString())
            val e = parse(to.text.toString())
            if (s == null || e == null || s == e) {
                text("Вікно — у форматі ГГ:ХХ, початок і кінець різні.", Palette.WARN)
            } else {
                call("set", Bundle().apply { putInt("windowStart", s); putInt("windowEnd", e) })
            }
        }, lp(WRAP, a.dp(72)).apply { leftMargin = a.dp(16) })
        box.addView(row, lp(MATCH, WRAP).apply { bottomMargin = a.dp(8) })
        text("Ставимо лише коли все разом: вікно, полотно стоїть за свіжими кадрами, немає тренування, програми чи маршруту, ніхто не торкався екрана ≥ 15 хв.", Palette.TEXT_3, 22)
        b.getString("last").orEmpty().takeIf { it.isNotEmpty() }?.let { text("Останнє автооновлення: $it") }
        b.getString("postpone").orEmpty().takeIf { it.isNotEmpty() }?.let { text("Відкладено: $it", Palette.TEXT_3) }
        if (owner) {
            box.addView(a.button("Зняти режим власника", 24) { confirmClear() }, lp(WRAP, a.dp(72)).apply { bottomMargin = a.dp(16) })
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(a)
            .setMessage("Зняти режим власника пристрою з агента оновлень? Автооновлення вимкнеться; повернути — лише через adb (dpm set-device-owner).")
            .setPositiveButton("Зняти") { _, _ -> call("clearOwner", null) }
            .setNegativeButton("Залишити", null)
            .show()
    }

    private fun timeEdit(v: String) = EditText(a).apply {
        setText(v)
        inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
        textSize = 26f
        setTextColor(Palette.TEXT)
        setSingleLine()
        background = rounded(Palette.SURFACE_2, a.dp(12))
        setPadding(a.dp(16), 0, a.dp(16), 0)
    }

    private fun text(t: String, color: Int = Palette.TEXT_2, size: Int = 24): TextView =
        a.label(t, size, color).also { box.addView(it, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) }) }

    private fun hm(m: Int) = "%02d:%02d".format(m / 60, m % 60)

    private fun parse(t: String): Int? {
        val p = t.trim().split(':')
        val h = p.getOrNull(0)?.toIntOrNull() ?: return null
        val m = p.getOrNull(1)?.toIntOrNull() ?: return null
        return if (p.size == 2 && h in 0..23 && m in 0..59) h * 60 + m else null
    }
}
