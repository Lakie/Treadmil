package io.github.lakie.treadmill.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.Switch
import android.widget.TextView
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.R
import io.github.lakie.treadmill.api.ITreadmill
import io.github.lakie.treadmill.api.ITreadmillListener
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.api.TreadmillState
import io.github.lakie.treadmill.app.service.TreadmillService
import java.util.Locale

/**
 * Етап 2: мінімальний екран перевірки сервісу — стан доріжки з `ITreadmill` (швидкість, час,
 * дистанція, пульс, нахил, зв'язок) і кнопки, зокрема «Стоп». Перемикач «доріжка / емулятор».
 * Повний UI — етап 3. Класичні View (Compose — після спайку С1, ADR 0001, Р2).
 *
 * Екран — клієнт сервісу з роллю UI (дії людини). Якщо екран закриється чи впаде, сервіс лише
 * забирає в нього керування; полотно лишається як було.
 */
class MainActivity : Activity() {
    private var service: ITreadmill? = null
    private var token = 0L
    private var lastState: TreadmillState? = null
    private var healthySent = false
    private var emulatorKeyPulled = false

    /** Binder-ключ цього екрана: його смерть сервіс бачить і знімає керування (без STOP). */
    private val clientKey = Binder()

    private lateinit var connectionView: TextView
    private lateinit var statusView: TextView
    private lateinit var resultView: TextView
    private lateinit var emulatorSwitch: Switch

    private val listener = object : ITreadmillListener.Stub() {
        override fun onState(state: TreadmillState?) {
            if (state != null) runOnUiThread { render(state) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = ITreadmill.Stub.asInterface(binder)
            service = s
            try {
                s.registerListener(listener)
                val t = s.requestControl(TreadmillApi.ROLE_UI, clientKey)
                token = if (t > 0) t else 0
                if (t <= 0) showResult("requestControl", (-t).toInt())
                render(s.state)
            } catch (e: RemoteException) {
                resultView.text = e.toString()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            token = 0
            connectionView.setText(R.string.service_disconnected)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        connectionView = findViewById(R.id.connection)
        statusView = findViewById(R.id.status)
        resultView = findViewById(R.id.result)
        emulatorSwitch = findViewById(R.id.emulatorSwitch)

        val key = if (BuildConfig.OTA_MANIFEST_PUBKEY.isNotEmpty()) R.string.ota_key_set else R.string.ota_key_missing
        findViewById<TextView>(R.id.version).text = listOf(
            getString(R.string.version_format, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
            getString(R.string.build_format, BuildConfig.BUILD_NUMBER, BuildConfig.GIT_SHA.take(SHORT_SHA), BuildConfig.OTA_CHANNEL),
            getString(R.string.ota_format, BuildConfig.OTA_REPO, getString(key)),
        ).joinToString("  ·  ")

        // «Стоп» — завжди доступний, навіть без зв'язку (кадр піде, щойно лінк живий).
        bind(R.id.stop) { s -> s.stop(token) }
        bind(R.id.start) { s -> s.start(token, START_SPEED, 0) }
        bind(R.id.speedUp) { s -> s.setSpeed(token, (lastState?.speedTenthsKmh ?: 0) + SPEED_STEP) }
        bind(R.id.speedDown) { s -> s.setSpeed(token, (lastState?.speedTenthsKmh ?: 0) - SPEED_STEP) }
        bind(R.id.inclineUp) { s -> s.setIncline(token, (lastState?.inclinePercent ?: 0) + 1) }
        bind(R.id.inclineDown) { s -> s.setIncline(token, (lastState?.inclinePercent ?: 0) - 1) }
        bind(R.id.resume) { s -> s.resume(token) }
        bind(R.id.emuStart) { s -> s.emulatorKey(TreadmillApi.KEY_START) }
        bind(R.id.emuStop) { s -> s.emulatorKey(TreadmillApi.KEY_STOP) }
        bind(R.id.emuSpeedUp) { s -> s.emulatorKey(TreadmillApi.KEY_SPEED_UP) }
        bind(R.id.emuKey) { s ->
            emulatorKeyPulled = !emulatorKeyPulled
            s.emulatorKey(if (emulatorKeyPulled) TreadmillApi.KEY_PULL else TreadmillApi.KEY_INSERT)
        }
        emulatorSwitch.setOnCheckedChangeListener(modeListener)

        TreadmillService.start(this)
        bindService(Intent(this, TreadmillService::class.java), connection, Context.BIND_AUTO_CREATE)
        notifyUpdater(ACTION_APP_STARTED)
    }

    override fun onDestroy() {
        service?.let {
            try {
                it.unregisterListener(listener)
                if (token > 0) it.releaseControl(token)
            } catch (_: RemoteException) {
                // сервіс уже недоступний
            }
        }
        unbindService(connection)
        super.onDestroy()
    }

    private val modeListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        val s = service ?: return@OnCheckedChangeListener
        val code = try {
            s.setTransportMode(if (checked) TreadmillApi.MODE_EMULATOR else TreadmillApi.MODE_TREADMILL)
        } catch (_: RemoteException) {
            TreadmillApi.RESULT_UNAVAILABLE
        }
        showResult(getString(R.string.emulator_switch), code)
        lastState?.let(::render) // відмова — перемикач повертається до фактичного режиму
    }

    private fun bind(id: Int, action: (ITreadmill) -> Int) {
        val button = findViewById<Button>(id)
        button.filterTouchesWhenObscured = true
        button.setOnClickListener {
            val s = service ?: return@setOnClickListener
            val code = try {
                action(s)
            } catch (_: RemoteException) {
                TreadmillApi.RESULT_UNAVAILABLE
            }
            showResult(button.text.toString(), code)
        }
    }

    private fun render(s: TreadmillState) {
        lastState = s
        findViewById<TextView>(R.id.speed).text = getString(R.string.metric_speed, tenths(s.speedTenthsKmh))
        findViewById<TextView>(R.id.time).text = getString(R.string.metric_time, s.elapsedSeconds / 60, s.elapsedSeconds % 60)
        findViewById<TextView>(R.id.distance).text = getString(R.string.metric_distance, String.format(Locale.ROOT, "%.2f", s.distanceMeters / 1000.0))
        findViewById<TextView>(R.id.pulse).text = getString(R.string.metric_pulse, if (s.heartRateBpm > 0) s.heartRateBpm.toString() else "—")
        findViewById<TextView>(R.id.incline).text = getString(R.string.metric_incline, s.inclinePercent)

        val emulator = s.transportMode == TreadmillApi.MODE_EMULATOR
        val port = when {
            s.portOpen -> "відкрито, байтів ${s.bytesSinceOpen}"
            s.portError != null -> "помилка: ${s.portError}"
            else -> "закрито"
        }
        connectionView.text = getString(R.string.connection_format, CONNECTION[s.connection] ?: "?", if (emulator) "емулятор" else "доріжка", port)
        val extra = (if (s.automaticPaused) getString(R.string.status_paused) else "") +
            (if (s.keyRemovedSinceIdle) getString(R.string.status_key_removed) else "")
        statusView.text = getString(R.string.status_format, MOTION[s.motion] ?: "?", START[s.startPhase] ?: "?", s.automaticSource ?: "—", extra)

        emulatorSwitch.setOnCheckedChangeListener(null)
        emulatorSwitch.isChecked = emulator
        emulatorSwitch.setOnCheckedChangeListener(modeListener)
        findViewById<View>(R.id.emulatorKeys).visibility = if (emulator) View.VISIBLE else View.GONE

        // «Здорова» (Р7.7): UI відмальовано і сервіс доріжки відповідає.
        if (!healthySent) {
            healthySent = true
            window.decorView.post { notifyUpdater(ACTION_APP_HEALTHY) }
        }
    }

    private fun showResult(what: String, code: Int) {
        resultView.text = getString(R.string.result_format, what, RESULT[code] ?: "код $code")
    }

    private fun tenths(v: Int): String = "${v / 10}.${v % 10}"

    /** Сигнал OTA-агенту (явний компонент); якщо агента немає — нічого не відбувається. */
    private fun notifyUpdater(action: String) {
        val intent = Intent(action)
            .setComponent(ComponentName(BuildConfig.UPDATER_PACKAGE, UPDATER_RECEIVER))
            .putExtra(EXTRA_VERSION_CODE, BuildConfig.VERSION_CODE)
        sendBroadcast(intent)
    }

    // HOME-активність: «Назад» нікуди не веде.
    @Deprecated("Activity.onBackPressed застарів з API 33, але minSdk = 23")
    override fun onBackPressed() = Unit

    private companion object {
        const val SHORT_SHA = 7
        const val START_SPEED = 30
        const val SPEED_STEP = 5
        const val ACTION_APP_STARTED = "io.github.lakie.treadmill.action.APP_STARTED"
        const val ACTION_APP_HEALTHY = "io.github.lakie.treadmill.action.APP_HEALTHY"
        const val EXTRA_VERSION_CODE = "versionCode"
        const val UPDATER_RECEIVER = "io.github.lakie.treadmill.updater.agent.HealthReceiver"

        val CONNECTION = mapOf(
            TreadmillApi.CONNECTION_CONNECTED to "є",
            TreadmillApi.CONNECTION_STALE to "переривається",
            TreadmillApi.CONNECTION_LOST to "немає (зупинка — кнопкою Стоп або ключем)",
        )
        val MOTION = mapOf(
            TreadmillApi.MOTION_IDLE to "стоїть",
            TreadmillApi.MOTION_COUNTDOWN to "відлік",
            TreadmillApi.MOTION_MOVING to "рухається",
            TreadmillApi.MOTION_BRAKING to "гальмує",
            TreadmillApi.MOTION_UNKNOWN to "невідомо",
        )
        val START = mapOf(
            TreadmillApi.START_NONE to "—",
            TreadmillApi.START_STARTING to "START",
            TreadmillApi.START_COUNTDOWN to "відлік",
            TreadmillApi.START_SETTING_SPEED to "швидкість",
            TreadmillApi.START_SETTING_INCLINE to "нахил",
            TreadmillApi.START_DONE to "готово",
            TreadmillApi.START_ABORTED to "перервано",
        )
        val RESULT = mapOf(
            TreadmillApi.RESULT_OK to "прийнято",
            TreadmillApi.RESULT_NO_LINK to "немає зв'язку з клавіатурою",
            TreadmillApi.RESULT_NOT_IDLE to "полотно не стоїть",
            TreadmillApi.RESULT_NOT_MOVING to "полотно не рухається",
            TreadmillApi.RESULT_KEY_REMOVED to "ключ вийнято",
            TreadmillApi.RESULT_BUSY to "керує інше джерело",
            TreadmillApi.RESULT_PAUSED to "пауза після ручної зміни",
            TreadmillApi.RESULT_NOT_ALLOWED to "не дозволено",
            TreadmillApi.RESULT_CLOSED to "лінк закрито",
            TreadmillApi.RESULT_NEEDS_CONSENT to "потрібна згода на консолі",
            TreadmillApi.RESULT_INVALID_TOKEN to "немає керування",
            TreadmillApi.RESULT_NOT_SAFE to "доріжка не в спокої",
            TreadmillApi.RESULT_UNAVAILABLE to "сервіс без лінку",
            TreadmillApi.RESULT_NEEDS_CONSENT_LATER to "згода — після зупинки",
            TreadmillApi.RESULT_LIMIT to "забагато клієнтів",
        )
    }
}
