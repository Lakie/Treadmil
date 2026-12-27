package io.github.lakie.treadmill.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.lakie.treadmill.app.MainActivity

/**
 * Р4: сервіс стартує після завантаження і після оновлення застосунку (`MY_PACKAGE_REPLACED`) —
 * приєднується до доріжки, що вже працює. Команд руху при цьому не шле.
 *
 * Після оновлення консоль (HOME) виходить на передній план: встановлення можливе лише в спокої
 * після «Встановити» людини, тож людина чекає на оновлену консоль. Сам вихід нічого не шле.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> TreadmillService.start(context)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                TreadmillService.start(context)
                try {
                    context.startActivity(
                        Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e: RuntimeException) {
                    android.util.Log.w("TreadmillService", "консоль після оновлення", e)
                }
            }
        }
    }
}
