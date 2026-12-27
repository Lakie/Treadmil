package io.github.lakie.treadmill.control

/**
 * Коли сервіс доріжки (процес `:link`) може сказати OTA-агенту «версія здорова» (Р7.7), не
 * чекаючи, поки хтось відкриє консоль: після оновлення консоль сама на передній план не виходить,
 * і справну версію агент інакше відкотив би за строком.
 *
 * Умова: лінк відкрито (порт або емулятор) і стан розсилається **без перерв** щонайменше
 * [stableMs] у цьому процесі. Падіння процесу обнуляє відлік (новий екземпляр — з нуля), тож
 * сервіс, що падає в циклі швидше за [stableMs], сигналу не дає ніколи. Сигнал — один раз на
 * versionCode ([alreadySentFor] береться з prefs процесу).
 */
public class ServiceHealthSignal(
    private val versionCode: Int,
    alreadySentFor: Int?,
    private val stableMs: Long = STABLE_MS,
    private val maxGapMs: Long = MAX_GAP_MS,
) {
    private var okSince: Long? = null
    private var lastAt: Long? = null

    public var sent: Boolean = alreadySentFor == versionCode
        private set

    /**
     * Розсилка стану відбулась у момент [nowMs] (монотонний час); [linkOpen] — транспорт відкрито.
     * true — саме зараз надіслати «здорова» (і зберегти [versionCode] як надісланий).
     */
    public fun onBroadcast(nowMs: Long, linkOpen: Boolean): Boolean {
        if (sent) return false
        val last = lastAt
        lastAt = nowMs
        if (!linkOpen || (last != null && nowMs - last > maxGapMs)) {
            okSince = if (linkOpen) nowMs else null
            return false
        }
        val since = okSince ?: nowMs.also { okSince = it }
        if (nowMs - since < stableMs) return false
        sent = true
        return true
    }

    public companion object {
        public const val STABLE_MS: Long = 20_000

        /** Розсилка щонайменше раз на секунду (тік сервісу); довша перерва — щось зависло. */
        public const val MAX_GAP_MS: Long = 5_000
    }
}
