package io.github.lakie.treadmill.app.usb

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.LinearLayout
import io.github.lakie.treadmill.app.ui.Palette
import io.github.lakie.treadmill.app.ui.WRAP
import io.github.lakie.treadmill.app.ui.button
import io.github.lakie.treadmill.app.ui.dp
import io.github.lakie.treadmill.app.ui.horizontal
import io.github.lakie.treadmill.app.ui.label
import io.github.lakie.treadmill.app.ui.lp
import io.github.lakie.treadmill.usbmedia.PlayerStatus

/**
 * Тонка панель музики в статус-барі консолі: ⏮ ⏯ ⏭, гучність, назва треку; дотик на назву —
 * черга й перемішування. Видно на всіх вкладках, поки є черга. Лише плеєр — жодної доріжки.
 */
class MusicBar(private val a: Activity) {
    val view: LinearLayout = a.horizontal()
    private val title = a.label("", 20, Palette.TEXT_2).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = a.dp(360)
        setPadding(a.dp(12), 0, a.dp(12), 0)
        isClickable = true
        setOnClickListener { showQueue() }
    }
    private val toggle = small("⏯") { MusicPlayer.toggle() }

    init {
        view.addView(small("⏮") { MusicPlayer.previous() })
        view.addView(toggle)
        view.addView(small("⏭") { MusicPlayer.next() })
        view.addView(title, lp(WRAP, WRAP))
        view.addView(small("−") { MusicPlayer.volumeStep(a, false) })
        view.addView(small("+") { MusicPlayer.volumeStep(a, true) })
        view.visibility = View.GONE
        MusicPlayer.addListener { render() }
    }

    private fun small(text: String, action: () -> Unit): View =
        a.button(text, 22, Palette.SURFACE_2) { action() }.also { it.layoutParams = lp(a.dp(56), a.dp(52)).apply { rightMargin = a.dp(6) } }

    fun render() {
        val msg = MusicPlayer.message
        val cur = MusicPlayer.current
        val visible = cur != null || msg != null
        view.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        (toggle as android.widget.TextView).text = if (MusicPlayer.isPlaying) "⏸" else "▶"
        val t = msg ?: cur?.name.orEmpty()
        if (title.text.toString() != t) title.text = t
        title.setTextColor(if (msg != null || MusicPlayer.state.status == PlayerStatus.ERROR) Palette.WARN else Palette.TEXT_2)
    }

    private fun showQueue() {
        val items = MusicPlayer.upcoming()
        if (items.isEmpty()) {
            MusicPlayer.close()
            return
        }
        val pos = MusicPlayer.position
        val names = items.mapIndexed { i, n -> (if (i == pos) "▶ " else "") + n.name }.toTypedArray()
        AlertDialog.Builder(a)
            .setTitle("Черга · ${items.size}")
            .setItems(names) { _, which -> MusicPlayer.jumpTo(which) }
            .setPositiveButton(if (MusicPlayer.shuffled) "Без перемішування" else "Перемішати") { _, _ -> MusicPlayer.setShuffle(!MusicPlayer.shuffled) }
            .setNegativeButton("Закрити плеєр") { _, _ -> MusicPlayer.close() }
            .setNeutralButton("Назад", null)
            .show()
    }
}
