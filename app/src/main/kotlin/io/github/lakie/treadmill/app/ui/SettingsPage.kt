package io.github.lakie.treadmill.app.ui

import android.content.Intent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.diag.DiagFiles
import io.github.lakie.treadmill.app.diag.DiagNet
import io.github.lakie.treadmill.app.export.FileSink
import io.github.lakie.treadmill.app.export.ShareProvider
import io.github.lakie.treadmill.diag.DiagServer
import io.github.lakie.treadmill.app.usb.UsbVolumes
import io.github.lakie.treadmill.app.garmin.GarminActivity
import io.github.lakie.treadmill.app.export.StoragePermission
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.Page

/**
 * Налаштування (5.10), мінімум v1: Профілі · Оновлення · Компаньйон і звук · Дозволи застосунків ·
 * Android і застосунки · Діагностика · Про доріжку. Під час руху недоступні (лише перегляд).
 */
class SettingsPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.horizontal(Gravity.NO_GRAVITY).apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val sub = a.vertical()
    private val body = FrameLayout(a)
    private val content = a.vertical()
    private val lock = a.label("Налаштування — після тренування. Зараз полотно рухається.", 28, Palette.ON_WARN, bold = true).apply {
        gravity = Gravity.CENTER
        background = rounded(Palette.WARN, a.dp(12))
        setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16))
    }
    private var section = Section.UPDATES
    private val subButtons = LinkedHashMap<Section, TextView>()
    private var diag: TextView? = null
    private var emulatorSwitch: Switch? = null
    private var emulatorKeys: View? = null
    private var voiceSettings: VoiceSettingsView? = null
    private var hrSettings: HeartRateSettings? = null

    private enum class Section(val title: String) {
        PROFILES("Профілі"),
        HEART_RATE("Пульсометр"),
        EXPORT("Експорт"),
        UPDATES("Оновлення"),
        COMPANION("Компаньйон і звук"),
        VOICE("Голосовий тренер"),
        PERMISSIONS("Дозволи застосунків"),
        ANDROID("Android і застосунки"),
        PLUGINS("Плагіни"),
        DIAGNOSTICS("Діагностика"),
        ABOUT("Про доріжку"),
    }

    init {
        Section.entries.forEach { s ->
            val b = a.button(s.title, 24, Palette.SURFACE, Palette.TEXT_2) { open(s) }.apply { gravity = Gravity.CENTER_VERTICAL }
            subButtons[s] = b
            sub.addView(b, lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(8) })
        }
        view.addView(sub, lp(a.dp(340), MATCH))
        view.space(a.dp(24))
        val scroll = ScrollView(a)
        scroll.addView(content.apply { setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24)) })
        scroll.background = rounded(Palette.SURFACE, a.dp(20))
        body.addView(scroll, flp(MATCH, MATCH))
        body.addView(lock, flp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = a.dp(24) })
        view.addView(body, lp(0, MATCH, 1f))
    }

    override fun onShow() = open(section)

    override fun onHide() {
        hrSettings?.onHide()
    }

    override fun render() {
        val moving = rt.telemetry.belt != Belt.IDLE && rt.telemetry.belt != Belt.UNKNOWN
        val s = rt.state
        // Під час бігу все заблоковано. Виняток — кнопки панелі емулятора в режимі EMULATOR:
        // там немає людини на полотні, а перевіркам (наприклад, «Ключ вийняти» під час бігу) вони
        // потрібні. Перемикач транспорту лишається заблокованим.
        val emulatorKeysLive = moving && s?.transportMode == TreadmillApi.MODE_EMULATOR && emulatorKeys != null
        // Голосовий тренер нічого не надсилає доріжці — його можна налаштувати й під час бігу.
        val voiceLive = moving && voiceSettings != null
        lock.text = when {
            emulatorKeysLive -> "Під час бігу — лише кнопки емулятора"
            voiceLive -> "Під час бігу — лише голосовий тренер"
            else -> "Налаштування — після тренування. Зараз полотно рухається."
        }
        lock.visibility = if (moving) View.VISIBLE else View.GONE
        content.setActive(!moving || emulatorKeysLive || voiceLive)
        setChildrenEnabled(content, !moving)
        if (emulatorKeysLive) emulatorKeys?.let { setChildrenEnabled(it, true) }
        if (voiceLive) voiceSettings?.let { setChildrenEnabled(it.root, true) }
        voiceSettings?.refresh()
        diag?.text = diagnostics()
        hrSettings?.refresh()
        emulatorSwitch?.let { sw ->
            sw.setOnCheckedChangeListener(null)
            sw.isChecked = s?.transportMode == TreadmillApi.MODE_EMULATOR
            sw.setOnCheckedChangeListener { _, checked -> Results.toast(a, rt.setTransportMode(checked)) }
        }
    }

    private fun setChildrenEnabled(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) setChildrenEnabled(v.getChildAt(i), enabled)
    }

    private fun open(s: Section) {
        section = s
        subButtons.forEach { (k, b) ->
            b.background = rounded(if (k == s) Palette.SURFACE_3 else Palette.SURFACE, a.dp(12))
            b.setTextColor(if (k == s) Palette.TEXT else Palette.TEXT_2)
        }
        content.removeAllViews()
        diag = null
        emulatorSwitch = null
        emulatorKeys = null
        voiceSettings = null
        hrSettings?.onHide()
        hrSettings = null
        content.addView(a.label(s.title, 36, Palette.TEXT, bold = true), lp(WRAP, WRAP).apply { bottomMargin = a.dp(24) })
        when (s) {
            Section.PROFILES -> profiles()
            Section.HEART_RATE -> hrSettings = HeartRateSettings(a, rt, content) { open(Section.HEART_RATE) }.also { it.build() }
            Section.EXPORT -> exportSection()
            Section.UPDATES -> updates()
            Section.COMPANION -> companion()
            Section.VOICE -> voiceSettings = VoiceSettingsView(a, rt, content) { open(Section.VOICE) }.also { it.build() }
            Section.PERMISSIONS -> permissions()
            Section.ANDROID -> android()
            Section.PLUGINS -> io.github.lakie.treadmill.app.plugin.PluginSettings(a, content) { open(Section.PLUGINS) }.build()
            Section.DIAGNOSTICS -> diagnosticsSection()
            Section.ABOUT -> about()
        }
        render()
    }

    private fun text(t: String, color: Int = Palette.TEXT_2, size: Int = 26) {
        content.addView(a.label(t, size, color), lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) })
    }

    private fun action(t: String, onClick: () -> Unit) {
        content.addView(a.button(t, 24) { onClick() }, lp(WRAP, a.dp(72)).apply { bottomMargin = a.dp(16) })
    }

    private fun profiles() {
        val p = rt.profile()
        text("Зараз: ${p.name}" + if (p.isGuest) " (без історії)" else " · макс. пульс ${p.maxHeartRate}")
        text("Особисті ліміти швидкості й нахилу діють у сервісі доріжки разом із загальними (менше значення).", Palette.TEXT_3, 24)
        action("Усі профілі — керувати") { shell.navigate(Page.PROFILES) }
        // Garmin Connect — окремо для кожного профілю (гість без історії — без Garmin).
        val all = rt.profiles.profiles().filter { !it.isGuest }
        if (all.isNotEmpty()) {
            content.addView(a.label("Garmin Connect", 28, Palette.TEXT, bold = true), lp(WRAP, WRAP).apply { topMargin = a.dp(16); bottomMargin = a.dp(12) })
            all.forEach { pr ->
                val status = rt.garmin.status(pr.id)?.let { "під'єднано (${it.accountLabel})" } ?: "не під'єднано"
                action("${pr.name} › Garmin Connect — $status") { a.startActivity(GarminActivity.intent(a, pr.id)) }
            }
            text("Неофіційний спосіб: Garmin може будь-коли його зламати.", Palette.TEXT_3, 22)
        }
    }

    /** Автоекспорт — за замовчуванням вимкнено; дозвіл на сховище просимо, коли людина вмикає перемикач. */
    private fun exportSection() {
        val exports = rt.exports
        content.addView(Switch(a).apply {
            text = "Автоекспорт після кожного тренування"
            textSize = 26f
            setTextColor(Palette.TEXT)
            isChecked = exports.autoExport && StoragePermission.granted(a)
            setOnCheckedChangeListener { sw, on ->
                if (!on) {
                    exports.autoExport = false
                    return@setOnCheckedChangeListener
                }
                StoragePermission.request(a) { granted ->
                    exports.autoExport = granted
                    if (!granted) {
                        sw.isChecked = false
                        Toast.makeText(a, "Без дозволу на сховище автоекспорт не працює", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(16) })
        text("Файли з пульсом і тренуваннями потрапляють у загальну теку Download — їх можуть прочитати інші застосунки.", Palette.WARN, 24)
        text("Збережене тренування профілю одразу записується у ${FileSink.DIR_DISPLAY} як TCX (Strava, Garmin Connect) і CSV (таблиця). Файли видно через USB.", Palette.TEXT_3, 24)
        text("Одне тренування — кнопки «Експорт» і «Поділитися» на сторінці тренування в Історії.", Palette.TEXT_3, 24)
        text("Пульс і тренування нікуди не надсилаються без вашої дії. Google Health — у наступних версіях.", Palette.TEXT_3, 24)
    }

    private fun updates() {
        text("Встановлено ${BuildConfig.VERSION_NAME} (код ${BuildConfig.VERSION_CODE}) · канал ${BuildConfig.OTA_CHANNEL}")
        text("Оновлення завантажує й ставить агент оновлень лише тоді, коли полотно стоїть. Під час бігу встановлення відкладається до зупинки.", Palette.TEXT_3, 24)
        // Автооновлення без підтвердження (device owner, docs/dev/auto-update.md).
        io.github.lakie.treadmill.app.update.AutoUpdateSettings(a, content).build()
        action("Відкрити агент оновлень") {
            val intent = a.packageManager.getLaunchIntentForPackage(BuildConfig.UPDATER_PACKAGE)
            if (intent == null) {
                Toast.makeText(a, "Агент оновлень не встановлено", Toast.LENGTH_LONG).show()
            } else {
                a.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun companion() {
        val p = rt.prefs
        val enabled = p.getBoolean(ConsoleRuntime.KEY_COMPANION, false)
        content.addView(Switch(a).apply {
            text = "Компаньйон (Raspberry Pi зі стрімом у центральне вікно)"
            textSize = 26f
            setTextColor(Palette.TEXT)
            isChecked = enabled
            setOnCheckedChangeListener { _, on ->
                rt.setFeature(ConsoleRuntime.KEY_COMPANION, on)
                open(Section.COMPANION)
            }
        }, lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(16) })
        if (!enabled) {
            text("Компаньйон — у наступних версіях. Увімкніть, якщо Raspberry Pi вже під'єднано.", Palette.TEXT_3, 24)
            return
        }
        val host = edit("Адреса (автоматично через USB-Ethernet — ${ConsoleRuntime.DEFAULT_COMPANION_HOST})", p.getString(ConsoleRuntime.KEY_COMPANION_HOST, "").orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val token = edit("Токен сполучення (COMPANION_TOKEN з Pi)", p.getString(ConsoleRuntime.KEY_COMPANION_TOKEN, "").orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        action("Зберегти") {
            p.edit()
                .putString(ConsoleRuntime.KEY_COMPANION_HOST, host.text.toString().trim())
                .putString(ConsoleRuntime.KEY_COMPANION_TOKEN, token.text.toString().trim())
                .apply()
            Toast.makeText(a, "Збережено", Toast.LENGTH_SHORT).show()
        }
        val bt = p.getBoolean(ConsoleRuntime.KEY_COMPANION_BT, false)
        text("Звук стріму — один вихід за раз:")
        val row = a.horizontal()
        row.addView(a.button("Динаміки консолі", 24, if (!bt) Palette.SURFACE_3 else Palette.SURFACE_2) { setBt(false) }, lp(WRAP, a.dp(72)))
        row.space(a.dp(16))
        row.addView(a.button("Bluetooth компаньйона", 24, if (bt) Palette.SURFACE_3 else Palette.SURFACE_2) { setBt(true) }, lp(WRAP, a.dp(72)))
        content.addView(row, lp(WRAP, WRAP).apply { bottomMargin = a.dp(16) })
        text("Звук ніколи не грає з двох виходів одночасно. Якщо зв'язок з компаньйоном зникне, він сам повернеться до «Динаміки консолі».", Palette.TEXT_3, 24)
    }

    private fun setBt(bt: Boolean) {
        rt.prefs.edit().putBoolean(ConsoleRuntime.KEY_COMPANION_BT, bt).apply()
        open(Section.COMPANION)
    }

    private fun edit(hint: String, value: String, type: Int): EditText {
        content.addView(a.label(hint, 22, Palette.TEXT_2))
        val e = EditText(a).apply {
            setText(value)
            inputType = type
            textSize = 26f
            setTextColor(Palette.TEXT)
            setSingleLine()
            background = rounded(Palette.SURFACE_2, a.dp(12))
            setPadding(a.dp(16), 0, a.dp(16), 0)
        }
        content.addView(e, lp(MATCH, a.dp(72)).apply { topMargin = a.dp(8); bottomMargin = a.dp(16) })
        return e
    }

    private fun permissions() {
        val apps = rt.grantedApps()
        if (apps.isEmpty()) {
            text("Жоден сторонній застосунок не має дозволу керувати доріжкою чи читати історію.", Palette.TEXT_3)
            return
        }
        apps.forEach { (pkg, caps) ->
            val row = a.horizontal()
            val what = caps.split(',').filter { it.isNotEmpty() }.joinToString(", ") {
                when (it) {
                    "START" -> "запуск"
                    "HISTORY" -> "історія тренувань"
                    else -> "керування"
                }
            }
            row.addView(a.label("${shell.appLabel(pkg)} — $what", 26, Palette.TEXT), lp(0, WRAP, 1f))
            row.addView(a.button("Відкликати", 24, Palette.DANGER_BG, Palette.DANGER) {
                Results.toast(a, rt.revokeApp(pkg))
                open(Section.PERMISSIONS)
            }, lp(WRAP, a.dp(72)))
            content.addView(row, lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) })
        }
        text("Відкликання знімає керування одразу; полотно лишається як було.", Palette.TEXT_3, 24)
    }

    private fun android() {
        action("Відкрити налаштування Android") { Apps.openAndroidSettings(a) }
        action("Стандартний лаунчер") { Apps.openStockLauncher(a) }
        action("Усі застосунки") { shell.navigate(Page.ALL_APPS) }
    }

    /** «Носії: …» — чи бачить планшет флешку з USB доріжки (docs/dev/usb-media.md). */
    private var volumesLabel: TextView? = null
    private val volumesListener: () -> Unit = { volumesLabel?.text = UsbVolumes.diagnostics() }

    private fun diagnosticsSection() {
        val vol = a.label(UsbVolumes.diagnostics(), 24, Palette.TEXT)
        if (volumesLabel == null) UsbVolumes.addListener(volumesListener)
        volumesLabel = vol
        val volRow = a.horizontal()
        volRow.addView(vol, lp(0, WRAP, 1f))
        volRow.addView(a.button("Оновити", 22) { UsbVolumes.refresh(a) }, lp(WRAP, a.dp(64)))
        content.addView(volRow, lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) })
        UsbVolumes.refresh(a)
        val sw = Switch(a).apply {
            text = "Емулятор (без доріжки)"
            textSize = 26f
            setTextColor(Palette.TEXT)
        }
        emulatorSwitch = sw
        content.addView(sw, lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(16) })
        content.addView(Switch(a).apply {
            text = "Кнопка «Пауза» (PAUSE не перевірено на доріжці)"
            textSize = 26f
            setTextColor(Palette.TEXT)
            isChecked = rt.features.pauseEnabled
            setOnCheckedChangeListener { _, on -> rt.setFeature(ConsoleRuntime.KEY_PAUSE, on) }
        }, lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(16) })
        val keys = a.horizontal()
        listOf(
            "▶ Старт" to TreadmillApi.KEY_START,
            "■ Стоп" to TreadmillApi.KEY_STOP,
            "+ Швидкість" to TreadmillApi.KEY_SPEED_UP,
            "Ключ вийняти" to TreadmillApi.KEY_PULL,
            "Ключ вставити" to TreadmillApi.KEY_INSERT,
        ).forEach { (t, k) -> keys.addView(a.button(t, 22) { Results.toast(a, rt.emulatorKey(k)) }, lp(WRAP, a.dp(72)).apply { rightMargin = a.dp(12) }) }
        text("Кнопки панелі емулятора (лише в режимі емулятора; доступні й під час бігу):", Palette.TEXT_3, 22)
        content.addView(keys, lp(WRAP, WRAP).apply { bottomMargin = a.dp(24) })
        emulatorKeys = keys
        logsSection()
        diag = a.label("", 22, Palette.TEXT_2).also { content.addView(it) }
    }

    /**
     * Журнал для дебагу (docs/dev/debug-logs.md): zip у Download або «Поділитися» — з будь-якої
     * мережі; «Логи по мережі» — HTTP лише для читання в локальній мережі з PIN, поки ввімкнено.
     */
    private fun logsSection() {
        content.addView(a.label("Журнал для дебагу", 28, Palette.TEXT, bold = true), lp(WRAP, WRAP).apply { topMargin = a.dp(8); bottomMargin = a.dp(12) })
        val row = a.horizontal()
        row.addView(a.button("Зберегти логи", 22) { saveLogs() }, lp(WRAP, a.dp(72)).apply { rightMargin = a.dp(12) })
        row.addView(a.button("Поділитися логами", 22) { shareLogs() }, lp(WRAP, a.dp(72)))
        content.addView(row, lp(WRAP, WRAP).apply { bottomMargin = a.dp(16) })
        val status = a.label("", 22, Palette.TEXT_2)
        lateinit var newPin: View
        newPin = a.button("Новий PIN", 22) {
            DiagNet.settings(a).newPin()
            showNet(status, newPin)
        }
        content.addView(Switch(a).apply {
            text = "Логи по мережі (порт ${DiagServer.DEFAULT_PORT})"
            textSize = 26f
            setTextColor(Palette.TEXT)
            isChecked = DiagNet.settings(a).enabled
            setOnCheckedChangeListener { _, on -> DiagNet.setEnabled(a, on) { a.runOnUiThread { showNet(status, newPin) } } }
        }, lp(MATCH, a.dp(72)))
        content.addView(status, lp(MATCH, WRAP).apply { bottomMargin = a.dp(8) })
        content.addView(newPin, lp(WRAP, a.dp(64)).apply { bottomMargin = a.dp(8) })
        text("У журналі немає токенів, email, паролів, серійних номерів, MAC і пульсу. Сервер лише читає журнал і нічого не може зробити з доріжкою.", Palette.TEXT_3, 22)
        showNet(status, newPin)
    }

    private fun showNet(status: TextView, newPin: View) {
        val s = DiagNet.settings(a)
        newPin.visibility = if (s.enabled) View.VISIBLE else View.GONE
        if (!s.enabled) {
            status.text = "Вимкнено. Увімкніть, щоб забирати логи з комп'ютера в тій самій мережі (curl або tools/fetch-logs.sh)."
            status.setTextColor(Palette.TEXT_3)
            return
        }
        val addr = DiagNet.addresses().ifEmpty { listOf("немає адреси в локальній мережі (Wi-Fi?)") }
        val running = if (DiagNet.isRunning) "" else " · сервер ще не запущено (порт зайнятий?)"
        status.text = "Поки перемикач увімкнено, логи доступні в локальній мережі.\n" +
            addr.joinToString("\n") { "http://$it/logs?pin=${s.pin}" } + "\nPIN: ${s.pin}$running"
        status.setTextColor(Palette.WARN)
    }

    private fun saveLogs() {
        StoragePermission.request(a) { granted ->
            if (!granted) {
                Toast.makeText(a, "Без дозволу на сховище файл не зберегти", Toast.LENGTH_LONG).show()
                return@request
            }
            Thread {
                val msg = try {
                    val f = java.io.File(DiagFiles.downloadsDir(), DiagFiles.zipName())
                    DiagFiles.writeZip(a, f)
                    android.media.MediaScannerConnection.scanFile(a, arrayOf(f.path), null, null)
                    "Збережено: Download/Treadmil/logs/${f.name}"
                } catch (e: java.io.IOException) {
                    "Не вдалося зберегти: ${e.javaClass.simpleName}"
                }
                a.runOnUiThread { Toast.makeText(a, msg, Toast.LENGTH_LONG).show() }
            }.start()
        }
    }

    private fun shareLogs() {
        Thread {
            val file = try {
                ShareProvider.cleanup(a, System.currentTimeMillis())
                java.io.File(ShareProvider.dir(a), DiagFiles.zipName()).also { DiagFiles.writeZip(a, it) }
            } catch (_: java.io.IOException) {
                null
            }
            a.runOnUiThread {
                if (file == null) {
                    Toast.makeText(a, "Не вдалося підготувати логи", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val uri = ShareProvider.uri(a, file)
                val send = Intent(Intent.ACTION_SEND).setType("application/zip")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, file.name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = android.content.ClipData.newRawUri(file.name, uri)
                try {
                    a.startActivity(Intent.createChooser(send, "Поділитися логами").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(a, "Немає застосунку, щоб поділитися", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun diagnostics(): String {
        val s = rt.state ?: return "Сервіс доріжки недоступний"
        val port = when {
            s.portOpen -> "відкрито, байтів ${s.bytesSinceOpen}"
            s.portError != null -> "помилка: ${s.portError}"
            else -> "закрито"
        }
        return listOf(
            "Режим: " + if (s.transportMode == TreadmillApi.MODE_EMULATOR) "емулятор" else "доріжка",
            "Порт: $port",
            "Зв'язок: ${s.connection} · полотно: ${s.motion} · старт: ${s.startPhase}",
            "Керує: ${s.automaticSource ?: "—"}" + if (s.automaticPaused) " (пауза)" else "",
            "Остання відповідь сервісу: ${Results.text(rt.lastResult)}",
            profileLine(),
        ).joinToString("\n")
    }

    /** Активний профіль і його ліміти: ліміт нахилу 0 блокує всі кнопки нахилу (R804). */
    private fun profileLine(): String {
        val p = rt.profile()
        val speed = p.maxSpeedTenthsKmh?.let { "${io.github.lakie.treadmill.console.Format.speed(it)} км/год" } ?: "без ліміту"
        val incline = p.maxInclinePercent?.let { "$it %" } ?: "без ліміту"
        return "Профіль: ${p.name} · ліміт швидкості $speed · нахилу $incline"
    }

    private fun about() {
        val key = if (BuildConfig.OTA_MANIFEST_PUBKEY.isNotEmpty()) "ключ маніфесту задано" else "OTA вимкнено (немає ключа маніфесту)"
        text("Версія ${BuildConfig.VERSION_NAME} (код ${BuildConfig.VERSION_CODE})")
        text("Збірка ${BuildConfig.BUILD_NUMBER} · ${BuildConfig.GIT_SHA.take(7)} · канал ${BuildConfig.OTA_CHANNEL}")
        text("OTA: ${BuildConfig.OTA_REPO} · $key")
        text("Аварійна зупинка — ключ безпеки або кнопка ■ на панелі доріжки.", Palette.WARN)
    }
}
