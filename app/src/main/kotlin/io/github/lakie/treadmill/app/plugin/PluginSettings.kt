package io.github.lakie.treadmill.app.plugin

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.LinearLayout
import android.widget.Toast
import io.github.lakie.treadmill.app.export.StoragePermission
import io.github.lakie.treadmill.app.ui.Keyboard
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
import io.github.lakie.treadmill.mediaplugins.InstalledPlugin
import io.github.lakie.treadmill.mediaplugins.PluginStore
import io.github.lakie.treadmill.mediaplugins.VerifiedPlugin
import java.io.File

/**
 * «Налаштування › Плагіни» (docs/dev/media-plugins.md): додати з флешки / Download / URL релізу
 * (https, лише дотиком), підтвердження з назвою, версією, ліцензією, SHA-256 і відбитком ключа,
 * вимкнути/увімкнути, пріоритет для розширень, видалити.
 */
class PluginSettings(private val a: Activity, private val content: LinearLayout, private val reopen: () -> Unit) {
    fun build() {
        MediaPlugins.init(a)
        text("Плагіни додають формати, яких не відтворює вбудований плеєр (наприклад, AVI, WMA, AC3). " +
            "Плагін працює в окремому ізольованому процесі: без доступу до доріжки, мережі й даних консолі.", Palette.TEXT_2, 24)
        val row = a.horizontal()
        row.addView(a.button("Додати з флешки або Download", 22) { addFromStorage() }, lp(WRAP, a.dp(72)).apply { rightMargin = a.dp(12) })
        row.addView(a.button("Додати за посиланням", 22) { addFromUrl() }, lp(WRAP, a.dp(72)))
        content.addView(row, lp(MATCH, WRAP).apply { bottomMargin = a.dp(24) })
        val list = MediaPlugins.list()
        if (list.isEmpty()) text("Плагінів не встановлено.", Palette.TEXT_3)
        list.forEach { content.addView(card(it), lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) }) }
    }

    private fun card(p: InstalledPlugin): LinearLayout {
        val m = p.manifest
        val c = a.vertical().apply {
            background = rounded(Palette.SURFACE_2, a.dp(16))
            setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(16))
        }
        c.addView(a.label("${m.name} ${m.version}", 26, Palette.TEXT, bold = true))
        val formats = (m.videoExtensions + m.audioExtensions).sorted().joinToString(", ")
        c.addView(a.label("Формати: $formats\nЛіцензія: ${m.license} · джерело: ${m.source}\nКлюч: ${p.fingerprint}", 20, Palette.TEXT_2))
        val prio = MediaPlugins.priorities().filterValues { it == p.id }.keys.sorted()
        if (prio.isNotEmpty()) c.addView(a.label("Завжди цим плагіном: ${prio.joinToString(", ")}", 20, Palette.PRIMARY))
        if (!p.enabled) c.addView(a.label("Вимкнено: ${p.disabledReason}", 20, Palette.WARN))
        val actions = a.horizontal()
        actions.addView(a.button(if (p.enabled) "Вимкнути" else "Увімкнути", 20) {
            MediaPlugins.setEnabled(p.id, !p.enabled)
            reopen()
        }, lp(WRAP, a.dp(60)).apply { rightMargin = a.dp(12) })
        actions.addView(a.button("Пріоритет…", 20) { priorityDialog(p) }, lp(WRAP, a.dp(60)).apply { rightMargin = a.dp(12) })
        actions.addView(a.button("Видалити", 20, Palette.DANGER_BG, Palette.DANGER) { uninstall(p) }, lp(WRAP, a.dp(60)))
        c.addView(actions, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        return c
    }

    private fun priorityDialog(p: InstalledPlugin) {
        val exts = (p.manifest.videoExtensions + p.manifest.audioExtensions).sorted()
        val checked = BooleanArray(exts.size) { MediaPlugins.priority(exts[it]) == p.id }
        AlertDialog.Builder(a)
            .setTitle("Відкривати плагіном «${p.manifest.name}» замість вбудованого")
            .setMultiChoiceItems(exts.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Зберегти") { _, _ ->
                exts.forEachIndexed { i, e ->
                    val cur = MediaPlugins.priority(e)
                    if (checked[i]) MediaPlugins.setPriority(e, p.id) else if (cur == p.id) MediaPlugins.setPriority(e, null)
                }
                reopen()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun uninstall(p: InstalledPlugin) {
        AlertDialog.Builder(a)
            .setTitle("Видалити «${p.manifest.name}»?")
            .setMessage("Ключ підпису запам'ятовується: оновлення цього плагіна, підписане іншим ключем, буде відхилено. «Видалити й забути ключ» — щоб прийняти новий ключ.")
            .setPositiveButton("Видалити") { _, _ -> MediaPlugins.uninstall(p.id, false); reopen() }
            .setNeutralButton("Видалити й забути ключ") { _, _ -> MediaPlugins.uninstall(p.id, true); reopen() }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun addFromStorage() {
        StoragePermission.request(a) { granted ->
            if (!granted) return@request toast("Без дозволу на файли плагін не знайти")
            MediaPlugins.findArchives { files ->
                if (files.isEmpty()) return@findArchives toast("Файлів .tplug не знайдено на флешці й у Download")
                AlertDialog.Builder(a)
                    .setTitle("Виберіть плагін")
                    .setItems(files.map { it.name }.toTypedArray()) { _, i -> inspect(files[i]) }
                    .setNegativeButton("Скасувати", null)
                    .show()
            }
        }
    }

    private fun addFromUrl() {
        var dialog: AlertDialog? = null
        fun download(url: String) {
            toast("Завантажуємо…")
            MediaPlugins.download(url) { r ->
                r.onSuccess { (_, check) -> confirm(check) }.onFailure { toast("Не вдалося: ${it.message}") }
            }
        }
        // ✓ на клавіатурі — те саме, що «Завантажити».
        val e = Keyboard.field(a, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) { f ->
            dialog?.dismiss()
            download(f.text.toString())
        }.apply {
            hint = "https://github.com/…/releases/download/…/plugin.tplug"
        }
        dialog = AlertDialog.Builder(a)
            .setTitle("Посилання на файл плагіна (https)")
            .setView(e)
            .setPositiveButton("Завантажити") { _, _ -> download(e.text.toString()) }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun inspect(f: File) {
        MediaPlugins.inspect(f) { r -> r.onSuccess { confirm(it) }.onFailure { toast("Плагін відхилено: ${it.message}") } }
    }

    /** Людина бачить, що встановлює, і підтверджує (TOFU: перший раз — відбиток ключа). */
    private fun confirm(check: PluginStore.InstallCheck) {
        val (p: VerifiedPlugin, title: String, note: String) = when (check) {
            is PluginStore.InstallCheck.Rejected -> return AlertDialog.Builder(a).setTitle("Плагін відхилено").setMessage(check.reason).setPositiveButton("Зрозуміло", null).show().let {}
            is PluginStore.InstallCheck.New -> Triple(check.plugin, "Встановити новий плагін?", "Перше встановлення: запам'ятаємо цей ключ. Оновлення приймаються лише з ним.")
            is PluginStore.InstallCheck.Update -> Triple(
                check.plugin,
                if (check.from != null) "Оновити плагін?" else "Встановити плагін?",
                "Ключ той самий, що підтверджено раніше." + (check.from?.let { " Зараз: ${it.manifest.version}." } ?: ""),
            )
        }
        val m = p.manifest
        var installing = false
        AlertDialog.Builder(a)
            .setTitle(title)
            .setMessage(
                // Кожне поле окремим рядком: RTL-назва не переставить версію чи id (текст уже очищено від керівних символів).
                "Назва: ${m.name}\nВерсія: ${m.version}\nid: ${m.id}\n" +
                    "Формати: ${(m.videoExtensions + m.audioExtensions).sorted().joinToString(", ")}\n" +
                    "Ліцензія: ${m.license}\nДжерело: ${m.source}\nABI: ${m.abis.ifEmpty { listOf("лише Java") }.joinToString()}\n\n" +
                    "SHA-256 файлу:\n${p.archiveSha256}\n\nВідбиток ключа підпису:\n${p.fingerprint}\n\n$note",
            )
            .setPositiveButton("Встановити") { _, _ ->
                installing = true
                MediaPlugins.install(p) { r ->
                    r.onSuccess { toast("Встановлено: ${it.manifest.name} ${it.manifest.version}"); reopen() }
                        .onFailure { toast("Не вдалося: ${it.message}") }
                }
            }
            .setNegativeButton("Скасувати", null)
            // Скасовано (кнопкою, «назад», поза діалогом) — прибрати розпаковані для перевірки файли.
            .setOnDismissListener { if (!installing) MediaPlugins.discard(p) }
            .show()
    }

    private fun text(t: String, color: Int = Palette.TEXT_2, size: Int = 26) {
        content.addView(a.label(t, size, color), lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) })
    }

    private fun toast(t: String) {
        Toast.makeText(a, t, Toast.LENGTH_LONG).show()
    }
}
