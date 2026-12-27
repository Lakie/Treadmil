package io.github.lakie.treadmill.updater.agent

import android.app.IntentService
import android.content.Context
import android.content.Intent
import io.github.lakie.treadmill.updater.BundledTrust
import io.github.lakie.treadmill.updater.HealthSignalLog
import io.github.lakie.treadmill.updater.HealthVerdict
import io.github.lakie.treadmill.updater.diag.TlsCheck
import javax.net.ssl.HttpsURLConnection

/** Робочий потік агента: перевірка, здоров'я, відкат, діагностика TLS — по черзі, без паралелі. */
@Suppress("DEPRECATION") // IntentService застарів з API 30; minSdk = targetSdk = 23.
class UpdateService : IntentService("treadmill-updater") {

    @Deprecated("IntentService")
    override fun onHandleIntent(intent: Intent?) {
        val action = intent?.action ?: return
        val log = Agent.log(this)
        val engine = Agent.engine(this)
        when (action) {
            ACTION_CHECK -> {
                rescheduleIfWaiting(engine.evaluateHealth())
                engine.check()
            }
            // Кнопка «Встановити (доріжка стоїть)»: людина підтвердила; лише тут дозволено
            // системний діалог, якщо su недоступний.
            ACTION_CHECK_CONFIRMED -> {
                Agent.installProgress = Agent.PROGRESS_CHECKING
                try {
                    rescheduleIfWaiting(engine.evaluateHealth())
                    engine.check(userConfirmed = true, allowInteractive = true)
                } finally {
                    // Діалог не відкрився (доріжка не в спокої, немає збірки) — прогрес знімаємо.
                    if (Agent.installProgress == Agent.PROGRESS_CHECKING) Agent.installProgress = null
                }
            }
            ACTION_HEALTH -> rescheduleIfWaiting(engine.evaluateHealth())
            ACTION_APP_STARTED -> engine.onAppStartedWithoutHealth()
            ACTION_APP_HEALTHY -> {
                val code = intent.getIntExtra(Agent.EXTRA_VERSION_CODE, -1)
                // Джерело — щоб на пристрої відрізнити сигнал сервісу :link від консолі (run-1102.md).
                // Кожен сигнал, і повторний теж: інакше пізній сигнал :link на пристрої не видно (run-1110.md).
                log.append(HealthSignalLog.line(code, Agent.healthSourceLabel(intent.getStringExtra(Agent.EXTRA_SOURCE)), Agent.store(this).pending))
                engine.onHealthy(code)
            }
            ACTION_ROLLBACK -> engine.rollBackManually()
            ACTION_TLS -> {
                log.append("П8: лише системне сховище")
                TlsCheck.run(TlsCheck.DEFAULT_HOSTS, TlsCheck.DEFAULT_REDIRECTS, log::append)
                log.append("П8: система + вбудовані корені")
                val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
                try {
                    val tm = BundledTrust.composite(BundledTrust.systemTrustManager())
                    HttpsURLConnection.setDefaultSSLSocketFactory(BundledTrust.sslContext(tm).socketFactory)
                    TlsCheck.run(TlsCheck.DEFAULT_HOSTS, TlsCheck.DEFAULT_REDIRECTS, log::append)
                } finally {
                    HttpsURLConnection.setDefaultSSLSocketFactory(previous)
                }
            }
        }
    }

    private fun rescheduleIfWaiting(verdict: HealthVerdict?) {
        if (verdict == HealthVerdict.Waiting || verdict is HealthVerdict.RollBackDeferred) Agent.scheduleHealthCheck(this)
    }

    companion object {
        const val ACTION_CHECK = "check"
        const val ACTION_CHECK_CONFIRMED = "check_confirmed"
        const val ACTION_HEALTH = "health"
        const val ACTION_APP_STARTED = "app_started"
        const val ACTION_APP_HEALTHY = "app_healthy"
        const val ACTION_ROLLBACK = "rollback"
        const val ACTION_TLS = "tls"

        fun start(context: Context, action: String, versionCode: Int? = null, source: String? = null) {
            val intent = Intent(context, UpdateService::class.java).setAction(action)
            if (versionCode != null) intent.putExtra(Agent.EXTRA_VERSION_CODE, versionCode)
            if (source != null) intent.putExtra(Agent.EXTRA_SOURCE, source)
            context.startService(intent)
        }
    }
}
