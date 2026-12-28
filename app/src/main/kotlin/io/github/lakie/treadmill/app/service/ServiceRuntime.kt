package io.github.lakie.treadmill.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.app.UpdaterSignals
import io.github.lakie.treadmill.control.Capability
import io.github.lakie.treadmill.control.ControlCore
import io.github.lakie.treadmill.control.EmulatorTransport
import io.github.lakie.treadmill.control.GrantKeys
import io.github.lakie.treadmill.control.GrantStore
import io.github.lakie.treadmill.control.LinkHost
import io.github.lakie.treadmill.control.ServiceHealthSignal
import io.github.lakie.treadmill.control.TransportMode
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.diag.DiagTransport
import io.github.lakie.treadmill.app.diag.DiagFiles
import io.github.lakie.treadmill.app.hr.BleHeartRate
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.Transport
import io.github.lakie.treadmill.protocol.TreadmillLimits
import io.github.lakie.treadmill.serial.SerialPort
import java.io.IOException
import java.security.MessageDigest

/**
 * Усе, що живе в процесі `:link` один раз: ядро керування, хост лінку, розсилка стану.
 * Створюється сервісом; [ConsentActivity] (той самий процес) бере його через [instance].
 */
internal class ServiceRuntime private constructor(private val context: Context) {
    // Діагностичний журнал процесу :link — першим, щоб бачити старт (docs/dev/debug-logs.md).
    private val diag = Diag.install(DiagFiles.dir(context), "link").also {
        it.log("app", "процес :link стартував, версія ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
    }
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val broadcastThread = HandlerThread("treadmill-broadcast").apply { start() }
    private val broadcastHandler = Handler(broadcastThread.looper)

    @Volatile
    private var broadcastScheduled = false
    private var lastBroadcastAt = 0L

    /** Розсилка стану клієнтам (≤ 10 Гц); задає сервіс. */
    @Volatile
    var onBroadcast: () -> Unit = {}

    val ownCerts: Set<String> = Signing.certsOf(context, context.packageName)

    val core = ControlCore(
        ownCerts = ownCerts,
        grants = PrefsGrantStore(prefs),
        onConsentRequested = { main.post { showConsent() } },
        onConsentDeferred = { main.post { notifyDeferredConsent(it) } },
        // Полотно рушило, поки діалог згоди на екрані: закрити його, запит знову чекає зупинки.
        onConsentWithdrawn = {
            main.post {
                ConsentActivity.refresh()
                notifyDeferredConsent(it)
            }
        },
    )

    val host = LinkHost(
        core = core,
        openTransport = ::openTransport,
        initialMode = savedMode(),
        onChanged = ::scheduleBroadcast,
        log = {
            Log.i(TAG, it)
            diag.log("port", it)
        },
    )

    /**
     * BLE-пульсометр живе тут, у `:link` (docs/dev/heart-rate.md): пульс — частина стану доріжки
     * для програм і сторонніх застосунків, з'єднання переживає перезапуск UI. Доріжці нічого не шле.
     */
    val heartRate = BleHeartRate(context) { scheduleBroadcast() }
    private var wasIdle = true

    /** «Здорова» для OTA-агента без консолі на екрані: лінк відкрито й стан розсилається ≥ 20 с. */
    private val health = ServiceHealthSignal(BuildConfig.VERSION_CODE, prefs.getInt(KEY_HEALTHY_SENT, -1).takeIf { it >= 0 })

    private val tick = object : Runnable {
        override fun run() {
            scheduleBroadcast()
            // Старт тренування: пульсометр під'єднати зараз, не чекаючи backoff.
            val idle = host.state().motion.let { it == Motion.IDLE || it == Motion.UNKNOWN }
            if (wasIdle && !idle) heartRate.kick()
            wasIdle = idle
            // Запити згоди, що прийшли під час бігу, — показати, щойно полотно зупинилось.
            if (core.releaseDeferredConsents(System.nanoTime()).isNotEmpty()) {
                main.post {
                    cancelDeferredNotification()
                    showConsent()
                }
            }
            broadcastHandler.postDelayed(this, TICK_MS)
        }
    }

    init {
        // Ліміти профілю переживають рестарт процесу :link (до першого виклику від консолі).
        core.setLimits(limitsOf(prefs.getInt(KEY_LIMIT_SPEED, NO_LIMIT), prefs.getInt(KEY_LIMIT_INCLINE, NO_LIMIT)))
        host.start()
        broadcastHandler.postDelayed(tick, TICK_MS)
    }

    /** Особисті ліміти профілю (від'ємне — без обмеження, 0 — справжній ліміт); зберігаються в prefs цього процесу. */
    fun setProfileLimits(maxSpeedTenthsKmh: Int, maxInclinePercent: Int) {
        val limits = limitsOf(maxSpeedTenthsKmh, maxInclinePercent)
        prefs.edit().putInt(KEY_LIMIT_SPEED, maxSpeedTenthsKmh).putInt(KEY_LIMIT_INCLINE, maxInclinePercent).apply()
        core.setLimits(limits)
        Log.i(TAG, "ліміти профілю: ${limits.maxSpeedTenthsKmh / 10.0} км/год, ${limits.maxInclinePercent} %")
        diag.log("profile", "ліміти сервісу: швидкість ≤ ${limits.maxSpeedTenthsKmh}, нахил ≤ ${limits.maxInclinePercent} (запит $maxSpeedTenthsKmh/$maxInclinePercent)")
    }

    private fun limitsOf(maxSpeed: Int, maxIncline: Int): TreadmillLimits {
        val d = TreadmillLimits.DEFAULT
        return TreadmillLimits(
            minSpeedTenthsKmh = d.minSpeedTenthsKmh,
            maxSpeedTenthsKmh = if (maxSpeed >= 0) maxSpeed.coerceIn(d.minSpeedTenthsKmh, d.maxSpeedTenthsKmh) else d.maxSpeedTenthsKmh,
            minInclinePercent = d.minInclinePercent,
            maxInclinePercent = if (maxIncline >= 0) maxIncline.coerceIn(d.minInclinePercent, d.maxInclinePercent) else d.maxInclinePercent,
        )
    }

    fun setMode(mode: TransportMode): Int {
        val code = host.switchMode(mode)
        if (code == io.github.lakie.treadmill.control.ResultCode.OK) prefs.edit().putString(KEY_MODE, mode.name).apply()
        return code
    }

    private fun savedMode(): TransportMode {
        val saved = prefs.getString(KEY_MODE, null)?.let { runCatching { TransportMode.valueOf(it) }.getOrNull() }
        // Debug-збірка за замовчуванням без доріжки; реліз — зі справжнім портом.
        return saved ?: if (BuildConfig.DEBUG) TransportMode.EMULATOR else TransportMode.TREADMILL
    }

    /** Транспорт у декораторі журналу: кадри TX/RX ідуть у журнал, обмін не змінюється. */
    private fun openTransport(mode: TransportMode): Transport {
        diag.log("port", "відкриття транспорту: $mode")
        val t = try {
            when (mode) {
                TransportMode.EMULATOR -> EmulatorTransport()
                TransportMode.TREADMILL -> try {
                    SerialPort.open()
                } catch (e: UnsatisfiedLinkError) {
                    throw IOException("JNI порту недоступний: ${e.message}")
                }
            }
        } catch (e: IOException) {
            diag.log("port", "помилка відкриття: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        return DiagTransport(t)
    }

    fun requestBroadcast() = scheduleBroadcast()

    /** Не частіше ніж раз на 100 мс; кадри клавіатури йдуть ~8 разів на секунду. Розсилка — лише в одному потоці. */
    private fun scheduleBroadcast() {
        if (broadcastScheduled) return
        broadcastScheduled = true
        val wait = (lastBroadcastAt + MIN_BROADCAST_MS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        broadcastHandler.postDelayed({
            broadcastScheduled = false
            lastBroadcastAt = SystemClock.uptimeMillis()
            try {
                onBroadcast()
                checkHealth()
            } catch (e: RuntimeException) {
                Log.w(TAG, "розсилка стану", e)
            }
        }, wait)
    }

    /** Потік розсилки. Сигнал — один раз на versionCode (prefs цього процесу). */
    private fun checkHealth() {
        if (health.sent) return
        if (!health.onBroadcast(SystemClock.uptimeMillis(), host.state().port.open)) return
        prefs.edit().putInt(KEY_HEALTHY_SENT, BuildConfig.VERSION_CODE).apply()
        UpdaterSignals.send(context, UpdaterSignals.ACTION_APP_HEALTHY, UpdaterSignals.SOURCE_SERVICE)
        Log.i(TAG, "OTA: «здорова» ${BuildConfig.VERSION_CODE} — лінк відкрито, стан розсилається ${ServiceHealthSignal.STABLE_MS / 1000} с")
        diag.log("ota", "«здорова» ${BuildConfig.VERSION_CODE} надіслано агенту")
    }

    /**
     * Неблокувальне сповіщення: сторонній застосунок просить керування, поки полотно рухається.
     * Діалог з'явиться після зупинки — людину на доріжці нічого не перекриває.
     */
    @Suppress("DEPRECATION") // Notification.Builder(Context) — API 23 без каналів.
    private fun notifyDeferredConsent(request: io.github.lakie.treadmill.control.ConsentRequest) {
        val pkg = request.packageName
        val history = request.capability == Capability.HISTORY
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val n = android.app.Notification.Builder(context)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(if (history) io.github.lakie.treadmill.R.string.consent_deferred_history_title else io.github.lakie.treadmill.R.string.consent_deferred_title))
            .setContentText(context.getString(if (history) io.github.lakie.treadmill.R.string.consent_deferred_history_text else io.github.lakie.treadmill.R.string.consent_deferred_text, pkg))
            .setPriority(android.app.Notification.PRIORITY_LOW)
            .build()
        nm.notify(DEFERRED_NOTIFICATION_ID, n)
    }

    private fun cancelDeferredNotification() {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(DEFERRED_NOTIFICATION_ID)
    }

    private fun showConsent() {
        if (core.pendingConsents().isEmpty()) return
        context.startActivity(Intent(context, ConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    companion object {
        private const val TAG = "TreadmillService"
        private const val PREFS = "treadmill_service"
        private const val KEY_MODE = "transport_mode"
        private const val KEY_HEALTHY_SENT = "ota_healthy_sent"
        private const val KEY_LIMIT_SPEED = "profile_limit_speed2"
        private const val KEY_LIMIT_INCLINE = "profile_limit_incline2" // v2: -1 — без ліміту, 0 — 0 %
        private const val NO_LIMIT = -1
        private const val MIN_BROADCAST_MS = 100L
        private const val TICK_MS = 1_000L
        private const val DEFERRED_NOTIFICATION_ID = 2

        @Volatile
        var instance: ServiceRuntime? = null
            private set

        /** Prefs процесу `:link` (дозволи застосунків); той самий екземпляр, що в [ServiceRuntime]. */
        fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        @Synchronized
        fun get(context: Context): ServiceRuntime = instance ?: ServiceRuntime(context.applicationContext).also { instance = it }
    }
}

/** Дозволи сторонніх застосунків — у SharedPreferences процесу сервісу. */
internal class PrefsGrantStore(private val prefs: SharedPreferences) : GrantStore {
    @Synchronized
    override fun granted(packageName: String, certSha256: Set<String>): Set<Capability> =
        prefs.getStringSet(PREFIX + GrantKeys.key(packageName, certSha256), null).orEmpty()
            .mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()

    @Synchronized
    override fun grant(packageName: String, certSha256: Set<String>, capability: Capability) {
        val key = PREFIX + GrantKeys.key(packageName, certSha256)
        val now = prefs.getStringSet(key, null).orEmpty() + capability.name
        prefs.edit().putStringSet(key, now).apply()
    }

    @Synchronized
    override fun revoke(packageName: String, capability: Capability) {
        val editor = prefs.edit()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(PREFIX) || GrantKeys.packageOf(key.removePrefix(PREFIX)) != packageName) continue
            @Suppress("UNCHECKED_CAST")
            val set = (value as? Set<String>).orEmpty() - capability.name
            editor.putStringSet(key, set)
        }
        editor.apply()
    }

    @Synchronized
    override fun grantedPackages(): Map<String, Set<Capability>> {
        val raw = HashMap<String, Set<Capability>>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(PREFIX)) continue
            @Suppress("UNCHECKED_CAST")
            raw[key.removePrefix(PREFIX)] = (value as? Set<String>).orEmpty().mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()
        }
        return GrantKeys.byPackage(raw)
    }

    private companion object {
        const val PREFIX = "grant:"
    }
}

/** SHA-256 сертифікатів підпису пакета (на API 23 — `GET_SIGNATURES`). */
internal object Signing {
    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    fun certsOf(context: Context, packageName: String): Set<String> = try {
        context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            .signatures?.map { sha256(it.toByteArray()) }?.toSet().orEmpty()
    } catch (_: PackageManager.NameNotFoundException) {
        emptySet()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
