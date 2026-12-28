package io.github.lakie.treadmill.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.export.StoragePermission
import io.github.lakie.treadmill.app.panel.PanelService
import io.github.lakie.treadmill.app.ui.Keyboard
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
        UpdaterSignals.send(this, UpdaterSignals.ACTION_APP_STARTED)
    }

    /** Дотик до консолі — для умови автооновлення «без дотиків ≥ 15 хв» (docs/dev/auto-update.md). */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        io.github.lakie.treadmill.app.update.ConsoleTouches.touched()
        // Дотик поза полем вводу — клавіатура ховається (сам дотик іде далі).
        Keyboard.onTouch(this, ev)
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Вікно втратило/повернуло фокус — відкрився чи закрився діалог (або шторка): клавіатура від
     * поля під ним не лишається висіти поверх консолі.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        Keyboard.hide(this)
    }

    override fun onStart() {
        super.onStart()
        PanelService.consoleVisible(this, true)
        rt.addListener(render)
        renderNow()
        main.postDelayed(clockTick, CLOCK_MS)
    }

    override fun onStop() {
        Keyboard.hide(this)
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

    /** Відповідь на запит дозволу: сховище (експорт, флешка) чи місцезнаходження (пошук пульсометра). */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (StoragePermission.onResult(requestCode, grantResults)) return
        if (io.github.lakie.treadmill.app.hr.LocationPermission.onResult(requestCode, grantResults)) return
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    private fun renderNow() {
        shell.render()
        // «Здорова» (Р7.7): UI відмальовано і сервіс доріжки відповідає.
        if (!healthySent && rt.state != null) {
            healthySent = true
            // Сервіс :link теж шле «здорова» сам (ServiceHealthSignal), консоль — коли UI живий.
            window.decorView.post { UpdaterSignals.send(this, UpdaterSignals.ACTION_APP_HEALTHY, UpdaterSignals.SOURCE_CONSOLE) }
        }
    }

    // HOME-активність: «Назад» нічого не зупиняє; поза тренуванням — на лаунчер.
    @Deprecated("Activity.onBackPressed застарів з API 33, але minSdk = 23")
    override fun onBackPressed() {
        val belt = rt.telemetry.belt
        if (belt == Belt.IDLE || belt == Belt.UNKNOWN) shell.navigate(Page.HOME)
    }

    private companion object {
        const val CLOCK_MS = 30_000L
    }
}
