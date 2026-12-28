package io.github.lakie.treadmill.updater.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.lakie.treadmill.updater.BundledTrust
import io.github.lakie.treadmill.updater.ChangeLog
import io.github.lakie.treadmill.updater.EngineConfig
import io.github.lakie.treadmill.updater.GateResolver
import io.github.lakie.treadmill.updater.HealthCheck
import io.github.lakie.treadmill.updater.ManifestVerifier
import io.github.lakie.treadmill.updater.OtaChannel
import io.github.lakie.treadmill.updater.TreadmillGate
import io.github.lakie.treadmill.updater.UpdateEngine
import java.io.File

/** Складання агента з адаптерів Android і розклад перевірок. */
object Agent {
    /**
     * Що зараз робить «Встановити» — для екрана агента й вікна перед системним діалогом.
     * `null` — нічого не відбувається. Лише в процесі агента.
     */
    @Volatile
    var installProgress: String? = null

    /** Журнал гейту лише змін стану (зонд порту й стан сервісу опитуються раз на секунди). */
    private var gateLog: ChangeLog? = null

    @Synchronized
    fun gateLog(context: Context): ChangeLog = gateLog ?: ChangeLog(log(context.applicationContext)::append).also { gateLog = it }

    const val PROGRESS_CHECKING = "Перевіряємо доріжку…"
    const val PROGRESS_PREPARING = "Готуємо встановлення…"

    const val ACTION_APP_STARTED = "io.github.lakie.treadmill.action.APP_STARTED"
    const val ACTION_APP_HEALTHY = "io.github.lakie.treadmill.action.APP_HEALTHY"
    const val EXTRA_VERSION_CODE = "versionCode"

    /** Хто надіслав «здорова»: [SOURCE_SERVICE] (`:link`) або [SOURCE_CONSOLE] (MainActivity). */
    const val EXTRA_SOURCE = "source"
    const val SOURCE_SERVICE = "service"
    const val SOURCE_CONSOLE = "console"

    fun healthSourceLabel(source: String?): String = when (source) {
        SOURCE_SERVICE -> "сервіс"
        SOURCE_CONSOLE -> "консоль"
        else -> "джерело невідоме"
    }

    private const val DEV_INTERVAL_MS = 5 * 60 * 1000L
    private const val STABLE_INTERVAL_MS = 4 * 60 * 60 * 1000L
    private const val AUTO_INTERVAL_MS = 30 * 60 * 1000L
    private const val HEALTH_DELAY_MS = HealthCheck.DEFAULT_TIMEOUT_MILLIS + 30_000L

    fun defaultChannel(): OtaChannel {
        val branch = BuildConfig.OTA_BRANCH
        return if (BuildConfig.OTA_CHANNEL == "dev" && branch.isNotBlank()) OtaChannel.Dev(branch) else OtaChannel.Stable
    }

    fun store(context: Context) = PrefsStore(context, defaultChannel())

    fun log(context: Context) = FileLog(context)

    /** null у збірці без ключа — OTA вимкнено. */
    private fun verifier(): ManifestVerifier? = try {
        ManifestVerifier.fromBase64(BuildConfig.OTA_MANIFEST_PUBKEY)
    } catch (_: Exception) {
        null // некоректний ключ = OTA вимкнено, а не падіння сервісу
    }

    /** Свіжий стан доріжки для гейту (не з головного потоку: Binder і, можливо, зонд порту). */
    fun gate(context: Context): TreadmillGate {
        val app = context.applicationContext
        val log = log(app)
        val changes = gateLog(app)
        val treadmill = TreadmillClient(app, BuildConfig.APP_PACKAGE, log::append, changes)
        return GateResolver.resolve(treadmill.gateView()) { SerialGate(changes).probePort() }
    }

    /** Гейт без зонда порту (див. [GateResolver.fromServiceOnly]); для опитування сторінкою агента. */
    fun gateFromService(context: Context): TreadmillGate? {
        val app = context.applicationContext
        return GateResolver.fromServiceOnly(TreadmillClient(app, BuildConfig.APP_PACKAGE, log = {}).gateView())
    }

    /**
     * @param silent тихе встановлення через `PackageInstaller`, якщо агент — власник пристрою:
     *   для автооновлення й для кнопки людини. Планова перевірка без автооновлення — false (лише
     *   готує файл, як раніше).
     */
    fun engine(context: Context, silent: Boolean = false): UpdateEngine {
        val app = context.applicationContext
        val log = log(app)
        val trust = BundledTrust.composite(BundledTrust.systemTrustManager())
        val treadmill = TreadmillClient(app, BuildConfig.APP_PACKAGE, log::append)
        return UpdateEngine(
            config = EngineConfig(
                repo = BuildConfig.OTA_REPO,
                verifier = verifier(),
                appPackage = BuildConfig.APP_PACKAGE,
                updaterPackage = app.packageName,
                updaterVersionCode = BuildConfig.VERSION_CODE,
                workDir = File(app.filesDir, "ota"),
                expectedSigners = AndroidApkInspector.ownSigners(app),
            ),
            http = OkHttpOta(trust),
            packages = AndroidPackages(app),
            installer = AgentInstaller(app, silent, log::append),
            store = store(app),
            // Порт має одного власника: поки сервіс його тримає, стан — з ITreadmill (Р7.1).
            gate = { gate(app) },
            // Р7.6 (лише тихі способи a/b; спосіб c його не викликає): сервіс перевіряє спокій і
            // закриває порт без STOP; відмова — відкласти.
            beforeInstall = { pkg -> pkg != BuildConfig.APP_PACKAGE || treadmill.prepareForUpdate() },
            log = log::append,
            inspector = AndroidApkInspector(app),
            // До pm install: встановлення :app не вбиває агента, але самооновлення в тому ж проході — так.
            onHealthWatchStarted = { scheduleHealthCheck(app) },
        )
    }

    fun schedule(context: Context) {
        val interval = when {
            store(context).channel is OtaChannel.Dev -> DEV_INTERVAL_MS
            // Автооновлення: нічне вікно (типово 3 год) не можна проспати 4-годинним інтервалом.
            AutoUpdate(context).active -> AUTO_INTERVAL_MS
            else -> STABLE_INTERVAL_MS
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + interval,
            interval,
            servicePending(context, UpdateService.ACTION_CHECK, REQUEST_CHECK),
        )
    }

    fun scheduleHealthCheck(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + HEALTH_DELAY_MS,
            servicePending(context, UpdateService.ACTION_HEALTH, REQUEST_HEALTH),
        )
    }

    private fun servicePending(context: Context, action: String, request: Int): PendingIntent =
        PendingIntent.getService(
            context,
            request,
            Intent(context, UpdateService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private const val REQUEST_CHECK = 1
    private const val REQUEST_HEALTH = 2
}
