package io.github.lakie.treadmill.updater.agent

import android.app.IntentService
import android.content.Context
import android.content.Intent
import io.github.lakie.treadmill.updater.BundledTrust
import io.github.lakie.treadmill.updater.CheckOutcome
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
            ACTION_CHECK, ACTION_CHECK_CONFIRMED -> {
                engine.evaluateHealth()
                val outcome = engine.check(userConfirmed = action == ACTION_CHECK_CONFIRMED)
                if (outcome == CheckOutcome.INSTALLED && Agent.store(this).pending != null) Agent.scheduleHealthCheck(this)
            }
            ACTION_HEALTH -> engine.evaluateHealth()
            ACTION_APP_STARTED -> engine.onAppStartedWithoutHealth()
            ACTION_APP_HEALTHY -> engine.onHealthy(intent.getIntExtra(Agent.EXTRA_VERSION_CODE, -1))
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

    companion object {
        const val ACTION_CHECK = "check"
        const val ACTION_CHECK_CONFIRMED = "check_confirmed"
        const val ACTION_HEALTH = "health"
        const val ACTION_APP_STARTED = "app_started"
        const val ACTION_APP_HEALTHY = "app_healthy"
        const val ACTION_ROLLBACK = "rollback"
        const val ACTION_TLS = "tls"

        fun start(context: Context, action: String, versionCode: Int? = null) {
            val intent = Intent(context, UpdateService::class.java).setAction(action)
            if (versionCode != null) intent.putExtra(Agent.EXTRA_VERSION_CODE, versionCode)
            context.startService(intent)
        }
    }
}
