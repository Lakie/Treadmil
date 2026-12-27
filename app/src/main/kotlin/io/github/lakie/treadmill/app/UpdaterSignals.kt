package io.github.lakie.treadmill.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.lakie.treadmill.BuildConfig

/**
 * Сигнали OTA-агенту (Р7.7): «стартувала» і «здорова». Явний компонент агента; приймач захищено
 * signature-дозволом `<агент>.permission.OTA_SIGNAL`, який має весь застосунок (і `:link`).
 * Агента немає — нічого не відбувається.
 */
object UpdaterSignals {
    const val ACTION_APP_STARTED = "io.github.lakie.treadmill.action.APP_STARTED"
    const val ACTION_APP_HEALTHY = "io.github.lakie.treadmill.action.APP_HEALTHY"
    private const val EXTRA_VERSION_CODE = "versionCode"
    private const val EXTRA_SOURCE = "source"

    /** Джерело «здорова» в журналі агента: «здорова (сервіс)» / «здорова (консоль)». */
    const val SOURCE_SERVICE = "service"
    const val SOURCE_CONSOLE = "console"
    private const val UPDATER_RECEIVER = "io.github.lakie.treadmill.updater.agent.HealthReceiver"

    fun send(context: Context, action: String, source: String? = null) {
        val intent = Intent(action)
            .setComponent(ComponentName(BuildConfig.UPDATER_PACKAGE, UPDATER_RECEIVER))
            .putExtra(EXTRA_VERSION_CODE, BuildConfig.VERSION_CODE)
        if (source != null) intent.putExtra(EXTRA_SOURCE, source)
        context.sendBroadcast(intent)
        io.github.lakie.treadmill.diag.Diag.log("ota", "сигнал агенту: ${action.substringAfterLast('.')}" + (source?.let { " ($it)" } ?: ""))
    }
}
