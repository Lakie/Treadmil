package io.github.lakie.treadmill.updater.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Після завантаження і після самооновлення: розклад і перевірка здоров'я та оновлень. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Agent.schedule(context)
        UpdateService.start(context, UpdateService.ACTION_CHECK)
    }
}

/**
 * Сигнали від :app (явний компонент). Відправника на API 23 перевірити не можна; підробка
 * «здоровий» лише завадить відкату — це прийнятно (Р7.7, Р12.2).
 */
class HealthReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = intent.getIntExtra(Agent.EXTRA_VERSION_CODE, -1)
        when (intent.action) {
            Agent.ACTION_APP_STARTED -> UpdateService.start(context, UpdateService.ACTION_APP_STARTED, code)
            Agent.ACTION_APP_HEALTHY -> UpdateService.start(context, UpdateService.ACTION_APP_HEALTHY, code)
        }
    }
}
