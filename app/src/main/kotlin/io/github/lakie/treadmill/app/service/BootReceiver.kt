package io.github.lakie.treadmill.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Р4: сервіс стартує після завантаження і після оновлення застосунку (`MY_PACKAGE_REPLACED`) —
 * приєднується до доріжки, що вже працює. Команд руху при цьому не шле.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> TreadmillService.start(context)
        }
    }
}
