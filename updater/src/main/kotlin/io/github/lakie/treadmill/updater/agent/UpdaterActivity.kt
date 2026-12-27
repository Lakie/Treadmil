package io.github.lakie.treadmill.updater.agent

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.lakie.treadmill.updater.OtaChannel
import io.github.lakie.treadmill.updater.TreadmillGate

/** Сторінка агента (Р7.1): версія, канал, стан, журнал; перевірити, встановити, відкат, П8. */
class UpdaterActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var channelEdit: EditText
    private lateinit var installButton: Button

    /**
     * Свіжий гейт зі стану сервісу (фоновий потік, раз на [REFRESH_MS]), **без зонда порту**.
     * Кнопка «Встановити» — при SAFE_IDLE або NO_FRAMES (порт мовчить: доріжки немає). Якщо сервіс
     * на емуляторі чи недоступний (`null`), стан справжнього порту знає лише зонд — кнопка активна,
     * а зонд і гейт робить [InstallPromptActivity] безпосередньо перед діалогом.
     */
    @Volatile private var needsProbe = false
    @Volatile private var gate: TreadmillGate? = null
    @Volatile private var gateAt = 0L
    private val gateExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply { textSize = 16f }
        root.addView(status)

        val channelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        channelEdit = EditText(this).apply {
            hint = "stable або dev:<гілка>"
            setSingleLine()
            setText(PrefsStore.formatChannel(Agent.store(this@UpdaterActivity).channel))
        }
        channelRow.addView(channelEdit, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        channelRow.addView(button("Зберегти канал") { saveChannel() })
        root.addView(channelRow)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(button("Перевірити зараз") { UpdateService.start(this, UpdateService.ACTION_CHECK) })
        installButton = button("Встановити (доріжка стоїть)") { confirmInstall() }.apply { isEnabled = false }
        buttons.addView(installButton)
        buttons.addView(button("Відкат") { confirmRollback() })
        buttons.addView(button("Діагностика TLS (П8)") { UpdateService.start(this, UpdateService.ACTION_TLS) })
        root.addView(buttons)

        logView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        root.addView(ScrollView(this).apply { addView(logView) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        Agent.schedule(this)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        super.onPause()
    }

    override fun onDestroy() {
        gateExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun saveChannel() {
        val parsed = PrefsStore.parseChannel(channelEdit.text.toString().trim())
        if (parsed == null) {
            channelEdit.error = "stable або dev:<гілка>"
            return
        }
        Agent.store(this).channel = parsed
        Agent.schedule(this)
        Agent.log(this).append("канал: ${PrefsStore.formatChannel(parsed)}")
        refresh()
    }

    private fun gateFresh(): Boolean =
        (needsProbe || InstallPromptActivity.allows(gate)) && SystemClock.elapsedRealtime() - gateAt < GATE_FRESH_MS

    private fun confirmInstall() {
        if (!gateFresh()) return
        AlertDialog.Builder(this)
            .setMessage("Полотно доріжки стоїть і на ньому нікого немає?")
            .setPositiveButton("Так, встановити") { _, _ ->
                if (gateFresh()) {
                    Agent.installProgress = Agent.PROGRESS_CHECKING
                    UpdateService.start(this, UpdateService.ACTION_CHECK_CONFIRMED)
                    refresh()
                }
            }
            .setNegativeButton("Ні", null)
            .show()
    }

    private fun confirmRollback() {
        AlertDialog.Builder(this)
            .setMessage("Повернути попередню версію консолі? Поточну буде позначено поганою.")
            .setPositiveButton("Відкат") { _, _ -> UpdateService.start(this, UpdateService.ACTION_ROLLBACK) }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun refresh() {
        gateExecutor.execute {
            try {
                val g = Agent.gateFromService(this)
                gate = g
                needsProbe = g == null
                gateAt = SystemClock.elapsedRealtime()
            } catch (_: RuntimeException) {
                gate = null
                needsProbe = false
            }
        }
        val progress = Agent.installProgress
        installButton.isEnabled = gateFresh() && progress == null
        val store = Agent.store(this)
        val app = AndroidPackages(this).versionCode(BuildConfig.APP_PACKAGE)
        val channel = store.channel
        val key = if (BuildConfig.OTA_MANIFEST_PUBKEY.isBlank()) "OTA ВИМКНЕНО (немає ключа маніфесту)" else "ключ маніфесту задано"
        status.text = buildString {
            progress?.let { appendLine("⏳ $it") }
            appendLine("Агент ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.GIT_SHA.take(SHORT_SHA)} · $key")
            appendLine("Консоль ${BuildConfig.APP_PACKAGE}: ${app ?: "не встановлена"}")
            appendLine(
                "Доріжка: " + when {
                    needsProbe -> "сервіс на емуляторі або недоступний — порт перевірю перед встановленням"
                    else -> (gate?.toString() ?: "—") + if (gateFresh()) "" else " · «Встановити» лише коли полотно стоїть"
                },
            )
            append("Канал: ${PrefsStore.formatChannel(channel)} → ${channel.manifestUrl(BuildConfig.OTA_REPO)}")
            store.pending?.let { append("\nОчікую «здоровий» від ${it.newVersionCode}") }
            if (store.badVersions.isNotEmpty()) append("\nПогані версії: ${store.badVersions.sorted().joinToString()}")
            if (channel is OtaChannel.Dev) append("\nТег: ${channel.tag}")
        }
        // Найновіші записи зверху: журнал відкривається на останньому, а не на найстарішому.
        logView.text = Agent.log(this).tail(LOG_LINES).lines().asReversed().joinToString("\n")
    }

    private companion object {
        const val REFRESH_MS = 1_000L
        const val GATE_FRESH_MS = 5_000L
        const val LOG_LINES = 200
        const val SHORT_SHA = 7
    }
}
