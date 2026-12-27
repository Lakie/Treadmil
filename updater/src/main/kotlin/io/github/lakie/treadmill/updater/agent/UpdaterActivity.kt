package io.github.lakie.treadmill.updater.agent

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.lakie.treadmill.updater.OtaChannel

/** Сторінка агента (Р7.1): версія, канал, стан, журнал; перевірити, встановити, відкат, П8. */
class UpdaterActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var channelEdit: EditText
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
        buttons.addView(button("Встановити (доріжка стоїть)") { confirmInstall() })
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

    private fun confirmInstall() {
        AlertDialog.Builder(this)
            .setMessage("Полотно доріжки стоїть і на ньому нікого немає?")
            .setPositiveButton("Так, встановити") { _, _ -> UpdateService.start(this, UpdateService.ACTION_CHECK_CONFIRMED) }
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
        val store = Agent.store(this)
        val app = AndroidPackages(this).versionCode(BuildConfig.APP_PACKAGE)
        val channel = store.channel
        val key = if (BuildConfig.OTA_MANIFEST_PUBKEY.isBlank()) "OTA ВИМКНЕНО (немає ключа маніфесту)" else "ключ маніфесту задано"
        status.text = buildString {
            appendLine("Агент ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.GIT_SHA.take(SHORT_SHA)} · $key")
            appendLine("Консоль ${BuildConfig.APP_PACKAGE}: ${app ?: "не встановлена"}")
            append("Канал: ${PrefsStore.formatChannel(channel)} → ${channel.manifestUrl(BuildConfig.OTA_REPO)}")
            store.pending?.let { append("\nОчікую «здоровий» від ${it.newVersionCode}") }
            if (store.badVersions.isNotEmpty()) append("\nПогані версії: ${store.badVersions.sorted().joinToString()}")
            if (channel is OtaChannel.Dev) append("\nТег: ${channel.tag}")
        }
        logView.text = Agent.log(this).tail(LOG_LINES)
    }

    private companion object {
        const val REFRESH_MS = 2_000L
        const val LOG_LINES = 200
        const val SHORT_SHA = 7
    }
}
