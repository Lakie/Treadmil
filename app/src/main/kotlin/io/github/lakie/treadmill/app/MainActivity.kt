package io.github.lakie.treadmill.app

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.export.StoragePermission
import io.github.lakie.treadmill.app.panel.PanelService
import io.github.lakie.treadmill.app.ui.Shell
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.Page

/**
 * Консоль доріжки — домашній екран планшета (ADR 0001, Р6): каркас A2 ([Shell]) поверх
 * [ConsoleRuntime]. Класичні View (Compose — після спайку С1, ADR Р2).
 *
 * **Інваріант (Р1):** жоден метод життєвого циклу нічого не шле на доріжку. Закриття,
 * згортання, HOME, падіння — полотно лишається як було; сервіс лише знімає з консолі керування.
 */
class MainActivity : Activity() {
    private lateinit var rt: ConsoleRuntime
    private lateinit var shell: Shell
    private var healthySent = false
    private val main = Handler(Looper.getMainLooper())
    private val render: () -> Unit = { renderNow() }
    private val clockTick = object : Runnable {
        override fun run() {
            shell.render()
            main.postDelayed(this, CLOCK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rt = ConsoleRuntime.get(this)
        shell = Shell(this, rt)
        setContentView(shell.root)
        notifyUpdater(ACTION_APP_STARTED)
    }

    override fun onStart() {
        super.onStart()
        PanelService.consoleVisible(this, true)
        rt.addListener(render)
        renderNow()
        main.postDelayed(clockTick, CLOCK_MS)
    }

    override fun onStop() {
        main.removeCallbacks(clockTick)
        rt.removeListener(render)
        shell.onStop()
        PanelService.consoleVisible(this, false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // «Додому» Android: у спокої — лаунчер; під час бігу — екран тренування. Нічого не шлемо.
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            val belt = rt.telemetry.belt
            shell.navigate(if (belt == Belt.IDLE || belt == Belt.UNKNOWN) Page.HOME else Page.WORKOUT)
        }
    }

    /** Відповідь на запит дозволу на сховище (кнопка «Експорт» чи перемикач автоекспорту). */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (!StoragePermission.onResult(requestCode, grantResults)) super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    private fun renderNow() {
        shell.render()
        // «Здорова» (Р7.7): UI відмальовано і сервіс доріжки відповідає.
        if (!healthySent && rt.state != null) {
            healthySent = true
            window.decorView.post { notifyUpdater(ACTION_APP_HEALTHY) }
        }
    }

    /** Сигнал OTA-агенту (явний компонент); якщо агента немає — нічого не відбувається. */
    private fun notifyUpdater(action: String) {
        val intent = Intent(action)
            .setComponent(ComponentName(BuildConfig.UPDATER_PACKAGE, UPDATER_RECEIVER))
            .putExtra(EXTRA_VERSION_CODE, BuildConfig.VERSION_CODE)
        sendBroadcast(intent)
    }

    // HOME-активність: «Назад» нічого не зупиняє; поза тренуванням — на лаунчер.
    @Deprecated("Activity.onBackPressed застарів з API 33, але minSdk = 23")
    override fun onBackPressed() {
        val belt = rt.telemetry.belt
        if (belt == Belt.IDLE || belt == Belt.UNKNOWN) shell.navigate(Page.HOME)
    }

    private companion object {
        const val CLOCK_MS = 30_000L
        const val ACTION_APP_STARTED = "io.github.lakie.treadmill.action.APP_STARTED"
        const val ACTION_APP_HEALTHY = "io.github.lakie.treadmill.action.APP_HEALTHY"
        const val EXTRA_VERSION_CODE = "versionCode"
        const val UPDATER_RECEIVER = "io.github.lakie.treadmill.updater.agent.HealthReceiver"
    }
}
