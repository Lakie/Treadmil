package io.github.lakie.treadmill.updater.agent

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import io.github.lakie.treadmill.export.ClockSanity
import io.github.lakie.treadmill.updater.AutoConditions
import io.github.lakie.treadmill.updater.AutoDecision
import io.github.lakie.treadmill.updater.AutoUpdatePolicy
import io.github.lakie.treadmill.updater.ConsoleActivity
import io.github.lakie.treadmill.updater.InstallWindow
import io.github.lakie.treadmill.updater.TreadmillGate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Автооновлення без підтвердження (`docs/dev/auto-update.md`): налаштування агента, стан консолі,
 * рішення й підсумки для налаштувань консолі. Лише рішення «ставити / ні» — доріжці нічого не шле.
 */
class AutoUpdate(private val context: Context) {
    private val prefs = context.getSharedPreferences("auto_update", Context.MODE_PRIVATE)

    val owner: Boolean get() = DeviceOwner.isOwner(context)

    /** За замовчуванням увімкнено (діє, лише коли агент — власник пристрою). */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(v) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

    var window: InstallWindow
        get() = try {
            InstallWindow(prefs.getInt(KEY_START, InstallWindow.DEFAULT.startMinute), prefs.getInt(KEY_END, InstallWindow.DEFAULT.endMinute))
        } catch (_: IllegalArgumentException) {
            InstallWindow.DEFAULT
        }
        set(w) = prefs.edit().putInt(KEY_START, w.startMinute).putInt(KEY_END, w.endMinute).apply()

    /** «28.12 03:12 — встановлено 0.1.0-dev.130». */
    val lastResult: String get() = prefs.getString(KEY_LAST, "").orEmpty()

    /** «28.12 02:05 — полотно рухалось». */
    val lastPostpone: String get() = prefs.getString(KEY_POSTPONE, "").orEmpty()

    /** Чи йти автоматичним шляхом на плановій перевірці. */
    val active: Boolean get() = enabled && owner

    /** Рішення зі свіжим станом консолі; відкладення запам'ятовується для налаштувань консолі. */
    fun decide(gate: TreadmillGate): AutoDecision {
        val c = Calendar.getInstance()
        val d = AutoUpdatePolicy.decide(
            AutoConditions(
                owner, enabled, window, c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE), gate, ConsoleState.read(context),
                clockValid = ClockSanity.isValid(System.currentTimeMillis()),
            ),
        )
        if (d is AutoDecision.Postponed) prefs.edit().putString(KEY_POSTPONE, "${stamp()} — ${d.reason}").apply()
        return d
    }

    fun recordInstalled(what: String) {
        prefs.edit().putString(KEY_LAST, "${stamp()} — $what").putString(KEY_POSTPONE, "").apply()
    }

    fun recordFailure(what: String) {
        prefs.edit().putString(KEY_LAST, "${stamp()} — $what").apply()
    }

    /** Нова версія не здорова — сповіщення (журнал пише рушій). */
    @Suppress("DEPRECATION") // Notification.Builder без каналу: API 23.
    fun notifyUnhealthy(versionCode: Int, reason: String) {
        recordFailure("версія $versionCode не здорова: $reason; повторно не ставиться")
        val n = Notification.Builder(context)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Оновлення консолі не вдалося")
            .setContentText("Версія $versionCode не здорова ($reason). Повторно не ставиться; відкат — через adb.")
            .setStyle(Notification.BigTextStyle().bigText("Версія $versionCode не здорова ($reason). Повторно не ставиться. Android не знижує версію без adb — див. docs/dev/auto-update.md."))
            .build()
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFY_UNHEALTHY, n)
    }

    /** Стан для налаштувань консолі ([StatusProvider]). */
    fun status(): Bundle = Bundle().apply {
        putBoolean(StatusProvider.KEY_OWNER, owner)
        putBoolean(StatusProvider.KEY_ENABLED, enabled)
        putInt(StatusProvider.KEY_WINDOW_START, window.startMinute)
        putInt(StatusProvider.KEY_WINDOW_END, window.endMinute)
        putString(StatusProvider.KEY_LAST, lastResult)
        putString(StatusProvider.KEY_POSTPONE, lastPostpone)
    }

    private fun stamp() = SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date())

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_START = "window_start"
        const val KEY_END = "window_end"
        const val KEY_LAST = "last"
        const val KEY_POSTPONE = "postpone"
        const val NOTIFY_UNHEALTHY = 7
    }
}

/**
 * Стан консолі з `:app` (`ConsoleStateProvider`, головний процес консолі): сесія, програма, інша
 * причина (маршрут), час від останнього дотику. Немає відповіді — null (= не ставити).
 */
object ConsoleState {
    fun read(context: Context): ConsoleActivity? = try {
        val b = context.contentResolver.call(Uri.parse("content://${BuildConfig.APP_PACKAGE}.consolestate"), "state", null, null)
        b?.takeIf { it.containsKey("idleMs") }?.let {
            ConsoleActivity(
                sessionActive = it.getBoolean("session", true),
                programActive = it.getBoolean("program", true),
                idleMillis = it.getLong("idleMs", 0L),
                blocker = it.getString("blocker"),
            )
        }
    } catch (_: RuntimeException) {
        null // консоль не встановлена, не та версія або впала — стан невідомий
    }
}
