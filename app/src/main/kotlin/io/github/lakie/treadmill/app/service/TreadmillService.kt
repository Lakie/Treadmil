package io.github.lakie.treadmill.app.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.util.Log
import io.github.lakie.treadmill.R
import io.github.lakie.treadmill.api.ITreadmill
import io.github.lakie.treadmill.api.ITreadmillListener
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.api.TreadmillState
import io.github.lakie.treadmill.app.MainActivity
import io.github.lakie.treadmill.app.hr.HeartRateView
import io.github.lakie.treadmill.control.Caller
import io.github.lakie.treadmill.control.ClientRole
import io.github.lakie.treadmill.control.ResultCode
import io.github.lakie.treadmill.control.StateView
import io.github.lakie.treadmill.control.TransportMode
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.hr.HrSource
import io.github.lakie.treadmill.hr.SensorLink
import io.github.lakie.treadmill.link.Connection
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.StartPhase

/**
 * `TreadmillService` (ADR 0001, Р1, Р4, Р5): foreground-сервіс в окремому процесі `:link`,
 * єдиний власник `/dev/ttyS3`. Наш UI, програми, `:updater` і сторонні застосунки керують
 * доріжкою лише через `ITreadmill`.
 *
 * Доступ (Р5): читання — дозвіл `READ_TREADMILL` або наш підпис; керування — токен, який наші
 * застосунки (signature-дозвіл `TREADMILL_ADMIN` або той самий сертифікат) отримують одразу, а
 * сторонні — після згоди на консолі. Сертифікат порівнюється в коді, бо на Android 6 дозвіл,
 * оголошений застосунком, установленим пізніше, викликачу не видається.
 *
 * **STOP сервіс не шле ніколи сам:** ні при смерті клієнта, ні при власному завершенні, ні при оновленні.
 */
class TreadmillService : Service() {
    private lateinit var runtime: ServiceRuntime
    private val listeners = object : RemoteCallbackList<ITreadmillListener>() {
        override fun onCallbackDied(callback: ITreadmillListener, cookie: Any?) {
            synchronized(listenerUids) { listenerUids.remove(callback.asBinder()) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        runtime = ServiceRuntime.get(this)
        runtime.onBroadcast = ::broadcast
        startForeground(NOTIFICATION_ID, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        // Процес зазвичай живе далі (START_STICKY); лінк не закриваємо — полотно не залежить від UI.
        runtime.onBroadcast = {}
        listeners.kill()
        super.onDestroy()
    }

    @Suppress("DEPRECATION") // Notification.Builder(Context) — єдиний варіант на API 23 (без каналів).
    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.service_notification_title))
            .setContentText(getString(R.string.service_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    /** Стан доріжки з пульсом вибраного джерела (BLE / поручні). */
    private fun state(): TreadmillState {
        val s = runtime.host.state()
        return toParcel(s, runtime.heartRate.merge(s.heartRateBpm))
    }

    private fun broadcast() {
        val state = state()
        val n = listeners.beginBroadcast()
        try {
            for (i in 0 until n) {
                try {
                    listeners.getBroadcastItem(i).onState(state)
                } catch (_: RemoteException) {
                    // Клієнт помер — RemoteCallbackList прибере його сам.
                }
            }
        } finally {
            listeners.finishBroadcast()
        }
    }

    // ------------------------------------------------------------------ Хто викликає

    private fun caller(): Caller {
        val uid = Binder.getCallingUid()
        val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid:$uid"
        val admin = checkCallingOrSelfPermission(packageName + TreadmillApi.ADMIN_PERMISSION_SUFFIX) == PackageManager.PERMISSION_GRANTED
        return Caller(uid, pkg, Signing.certsOf(this, pkg), hasSignaturePermission = admin)
    }

    /** Скільки підписок від uid. Окремий лічильник: `beginBroadcast` не можна кликати паралельно з розсилкою. */
    private val listenerUids = HashMap<IBinder, Int>()

    private fun listenersOf(uid: Int): Int = synchronized(listenerUids) { listenerUids.values.count { it == uid } }

    private fun requireRead(caller: Caller) {
        if (runtime.core.isTrusted(caller)) return
        if (checkCallingOrSelfPermission(packageName + TreadmillApi.READ_PERMISSION_SUFFIX) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("потрібен дозвіл ${packageName + TreadmillApi.READ_PERMISSION_SUFFIX}")
        }
    }

    private val binder = object : ITreadmill.Stub() {
        override fun apiVersion(): Int = TreadmillApi.API_VERSION

        override fun getState(): TreadmillState {
            requireRead(caller())
            return state()
        }

        override fun registerListener(listener: ITreadmillListener?) {
            val caller = caller()
            requireRead(caller)
            if (listener != null) {
                // Ліміт підписок на uid: інакше один застосунок роздує розсилку.
                if (listeners.registeredCallbackCount >= MAX_LISTENERS_TOTAL ||
                    (!runtime.core.isTrusted(caller) && listenersOf(caller.uid) >= MAX_LISTENERS_PER_UID)
                ) {
                    throw IllegalStateException("забагато підписок")
                }
                if (listeners.register(listener, caller.uid)) synchronized(listenerUids) { listenerUids[listener.asBinder()] = caller.uid }
            }
            runtime.requestBroadcast() // новий підписник одразу отримає стан (розсилка — лише в потоці розсилки)
        }

        override fun unregisterListener(listener: ITreadmillListener?) {
            if (listener != null && listeners.unregister(listener)) synchronized(listenerUids) { listenerUids.remove(listener.asBinder()) }
        }

        override fun requestControl(role: Int, client: IBinder?): Long {
            if (client == null) return -ResultCode.NOT_ALLOWED.toLong()
            val caller = caller()
            requireRead(caller) // керування без права читання стану не має сенсу (рев'ю етапу 2)
            val clientRole = when (role) {
                TreadmillApi.ROLE_UI -> ClientRole.UI
                TreadmillApi.ROLE_PROGRAM -> ClientRole.PROGRAM
                else -> ClientRole.EXTERNAL
            }
            val r = runtime.core.requestControl(caller, clientRole, client)
            Diag.log("cmd", "${caller.packageName} requestControl $clientRole → ${r.code}")
            if (r.code != ResultCode.OK) return -r.code.toLong()
            try {
                // Смерть клієнта: лише зняти керування, нічого не слати (інваріант Р1).
                client.linkToDeath({ runtime.core.clientDied(client) }, 0)
            } catch (_: RemoteException) {
                runtime.core.clientDied(client) // уже мертвий
                return -ResultCode.INVALID_TOKEN.toLong()
            }
            return r.token
        }

        // Рішення арбітра в журнал: хто, що просив, який результат (docs/dev/debug-logs.md).
        override fun releaseControl(token: Long): Int = caller().let { c -> runtime.core.releaseControl(c, token).also { cmd(c, "releaseControl", "", it) } }

        override fun start(token: Long, targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = caller().let { c ->
            runtime.core.start(c, token, targetSpeedTenthsKmh, targetInclinePercent).also { cmd(c, "START", "spd=$targetSpeedTenthsKmh incl=$targetInclinePercent", it) }
        }

        override fun setSpeed(token: Long, speedTenthsKmh: Int): Int = caller().let { c ->
            runtime.core.setSpeed(c, token, speedTenthsKmh).also { cmd(c, "SET_SPEED", "spd=$speedTenthsKmh", it) }
        }

        override fun setIncline(token: Long, inclinePercent: Int): Int = caller().let { c ->
            runtime.core.setIncline(c, token, inclinePercent).also { cmd(c, "SET_INCLINE", "incl=$inclinePercent", it) }
        }

        // STOP від клієнта (людина в нашому UI, сторонній застосунок з дозволом) — сервіс сам не шле.
        // Журнал — наступним рядком: у рядку STOP-ALLOWED лише один виклик stop (UiStopCallSitesTest).
        override fun stop(token: Long): Int = caller().let { c -> runtime.core.stop(c, token) to c } // STOP-ALLOWED: AIDL ITreadmill.stop
            .let { (code, c) -> cmd(c, "STOP", "", code); code }

        override fun resume(token: Long): Int = caller().let { c -> runtime.core.resume(c, token).also { cmd(c, "RESUME", "", it) } }

        override fun prepareForUpdate(): Int {
            val caller = caller()
            val code = runtime.host.prepareForUpdate(caller)
            Log.i(TAG, "prepareForUpdate від ${caller.packageName}: $code")
            Diag.log("ota", "prepareForUpdate від ${caller.packageName}: $code")
            return code
        }

        override fun setTransportMode(mode: Int): Int {
            if (!runtime.core.isTrusted(caller())) return ResultCode.NOT_ALLOWED
            val m = if (mode == TreadmillApi.MODE_EMULATOR) TransportMode.EMULATOR else TransportMode.TREADMILL
            return runtime.setMode(m).also { Diag.log("port", "режим транспорту $m → $it") }
        }

        override fun setProfileLimits(maxSpeedTenthsKmh: Int, maxInclinePercent: Int): Int {
            if (!runtime.core.isTrusted(caller())) return ResultCode.NOT_ALLOWED
            runtime.setProfileLimits(maxSpeedTenthsKmh, maxInclinePercent)
            return ResultCode.OK
        }

        override fun setHeartRateSensor(address: String?): Int {
            if (!runtime.core.isTrusted(caller())) return ResultCode.NOT_ALLOWED
            runtime.heartRate.setSensor(address)
            return ResultCode.OK
        }

        override fun grantedApps(): List<String> {
            if (!runtime.core.isTrusted(caller())) return emptyList()
            return runtime.core.grantedPackages().map { (pkg, caps) -> pkg + "|" + caps.joinToString(",") { it.name } }
        }

        override fun requestHistoryAccess(): Int {
            val caller = caller()
            // Лише ті, хто оголосив READ_HISTORY: інакше будь-який застосунок смикав би діалог згоди.
            if (!runtime.core.isTrusted(caller) &&
                checkCallingPermission(packageName + TreadmillApi.HISTORY_PERMISSION_SUFFIX) != PackageManager.PERMISSION_GRANTED
            ) {
                return ResultCode.NOT_ALLOWED
            }
            return runtime.core.requestHistoryAccess(caller)
        }

        override fun revokeApp(packageName: String?): Int {
            if (!runtime.core.isTrusted(caller())) return ResultCode.NOT_ALLOWED
            if (packageName.isNullOrEmpty()) return ResultCode.NOT_ALLOWED
            runtime.core.revokeAll(packageName)
            Log.i(TAG, "дозволи $packageName відкликано")
            return ResultCode.OK
        }

        override fun emulatorKey(key: Int): Int {
            if (!runtime.core.isTrusted(caller())) return ResultCode.NOT_ALLOWED
            val emulator = runtime.host.emulator() ?: return ResultCode.UNAVAILABLE
            Diag.log("cmd", "клавіша емулятора $key")
            emulator.keypad { t ->
                when (key) {
                    TreadmillApi.KEY_START -> t.pressStart()
                    TreadmillApi.KEY_STOP -> t.pressStop()
                    TreadmillApi.KEY_PULL -> t.pullKey()
                    TreadmillApi.KEY_INSERT -> t.insertKey()
                    TreadmillApi.KEY_SPEED_UP -> t.pressSpeedUp()
                    TreadmillApi.KEY_SPEED_DOWN -> t.pressSpeedDown()
                    else -> Unit
                }
            }
            return ResultCode.OK
        }
    }

    private fun cmd(c: Caller, action: String, detail: String, result: Int) {
        Diag.log("cmd", "${c.packageName} $action $detail → $result")
    }

    companion object {
        private const val TAG = "TreadmillService"
        private const val NOTIFICATION_ID = 1
        private const val MAX_LISTENERS_PER_UID = 4
        private const val MAX_LISTENERS_TOTAL = 64

        /** Запустити сервіс (лаунчер, завантаження, оновлення). */
        fun start(context: Context) {
            context.startService(Intent(context, TreadmillService::class.java))
        }

        fun toParcel(s: StateView, hr: HeartRateView? = null): TreadmillState = TreadmillState(
            apiVersion = TreadmillApi.API_VERSION,
            connection = when (s.connection) {
                Connection.CONNECTED -> TreadmillApi.CONNECTION_CONNECTED
                Connection.STALE -> TreadmillApi.CONNECTION_STALE
                Connection.LOST -> TreadmillApi.CONNECTION_LOST
            },
            motion = when (s.motion) {
                Motion.IDLE -> TreadmillApi.MOTION_IDLE
                Motion.COUNTDOWN -> TreadmillApi.MOTION_COUNTDOWN
                Motion.MOVING -> TreadmillApi.MOTION_MOVING
                Motion.BRAKING -> TreadmillApi.MOTION_BRAKING
                Motion.UNKNOWN -> TreadmillApi.MOTION_UNKNOWN
            },
            hasStatus = s.hasStatus,
            speedTenthsKmh = s.speedTenthsKmh,
            inclinePercent = s.inclinePercent,
            elapsedSeconds = s.elapsedSeconds,
            distanceMeters = s.distanceMeters,
            heartRateBpm = hr?.choice?.bpm ?: s.heartRateBpm,
            caloriesKcal = s.caloriesKcal,
            eventCode = s.eventCode,
            automaticSource = s.automaticSource,
            automaticPaused = s.automaticPaused,
            startPhase = when (s.startPhase) {
                StartPhase.NONE -> TreadmillApi.START_NONE
                StartPhase.STARTING -> TreadmillApi.START_STARTING
                StartPhase.COUNTDOWN -> TreadmillApi.START_COUNTDOWN
                StartPhase.SETTING_SPEED -> TreadmillApi.START_SETTING_SPEED
                StartPhase.SETTING_INCLINE -> TreadmillApi.START_SETTING_INCLINE
                StartPhase.DONE -> TreadmillApi.START_DONE
                StartPhase.ABORTED -> TreadmillApi.START_ABORTED
            },
            keyRemovedSinceIdle = s.keyRemovedSinceIdle,
            safeForUpdate = s.safeForUpdate,
            transportMode = if (s.port.mode == TransportMode.EMULATOR) TreadmillApi.MODE_EMULATOR else TreadmillApi.MODE_TREADMILL,
            portOpen = s.port.open,
            portError = s.port.error,
            portOpenForMs = s.port.openForMs,
            bytesSinceOpen = s.port.bytesSinceOpen,
            heartRateSource = when (hr?.choice?.source) {
                HrSource.BLE -> TreadmillApi.HR_SOURCE_BLE
                HrSource.HANDRAIL -> TreadmillApi.HR_SOURCE_HANDRAIL
                HrSource.NONE -> TreadmillApi.HR_SOURCE_NONE
                null -> if (s.heartRateBpm > 0) TreadmillApi.HR_SOURCE_HANDRAIL else TreadmillApi.HR_SOURCE_NONE
            },
            hrSensorState = when (hr?.link) {
                SensorLink.CONNECTING -> TreadmillApi.HR_SENSOR_CONNECTING
                SensorLink.CONNECTED -> TreadmillApi.HR_SENSOR_CONNECTED
                SensorLink.RECONNECTING -> TreadmillApi.HR_SENSOR_RECONNECTING
                SensorLink.BLUETOOTH_OFF -> TreadmillApi.HR_SENSOR_BLUETOOTH_OFF
                SensorLink.OFF, null -> TreadmillApi.HR_SENSOR_OFF
            },
            hrSensorBatteryPercent = hr?.batteryPercent ?: -1,
            hrSensorRssi = hr?.rssi ?: 0,
            distanceEstimated = s.distanceEstimated,
        )
    }
}
