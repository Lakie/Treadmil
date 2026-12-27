package io.github.lakie.treadmill.updater

/**
 * Рядок журналу агента для кожного сигналу «здорова», зокрема повторного (R804, run-1110.md):
 * консоль надсилає сигнал за секунди, сервіс `:link` — приблизно за 20 с, коли версію вже
 * зараховано. Без запису повторного сигналу перевірити `:link` на пристрої неможливо.
 */
public object HealthSignalLog {
    /** [pending] — очікуване встановлення **до** обробки сигналу. */
    public fun line(versionCode: Int, sourceLabel: String, pending: PendingInstall?): String {
        val base = "сигнал «здорова» $versionCode ($sourceLabel)"
        return when {
            pending == null -> "$base — версію вже зараховано"
            pending.newVersionCode != versionCode -> "$base — очікуємо ${pending.newVersionCode}, сигнал не про неї"
            else -> base
        }
    }
}
