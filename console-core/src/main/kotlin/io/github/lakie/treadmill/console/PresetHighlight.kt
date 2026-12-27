package io.github.lakie.treadmill.console

/**
 * Підсвітка пресетів швидкості чи нахилу (UI rev 7, `docs/ui/yuksi-proposal.md`, 16.3): пресет
 * вибраний, коли **показане задане значення** дорівнює значенню пресету. Показане = щойно запитане
 * з екрана, поки воно «в дорозі», інакше — значення з кадру доріжки. «В дорозі» знімається, коли
 * кадр показав запитане (підтверджено), показав інше значення, ніж до дотику (змінили з панелі),
 * минуло [PENDING_MS] або команда повернула помилку. Підсвітка — лише в [Belt.MOVING].
 *
 * Один екземпляр на показник (швидкість у десятих км/год, нахил у %).
 */
public class PresetHighlight(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var pending: Int? = null
    private var before = 0
    private var at = 0L

    /** Дотик до пресету [value]; [frameValue] — значення з кадру в момент дотику. */
    public fun onTap(value: Int, frameValue: Int) {
        pending = value
        before = frameValue
        at = clock()
    }

    /** Команду відхилено — далі лише кадр доріжки. */
    public fun onError() {
        pending = null
    }

    /** Показане задане значення для кадру з [frameValue]. */
    public fun shown(frameValue: Int): Int {
        val p = pending ?: return frameValue
        if (frameValue == p || frameValue != before || clock() - at >= PENDING_MS) {
            pending = null
            return frameValue
        }
        return p
    }

    /** Значення вибраного пресету або `null` (не рух — відлік, гальмування, спокій). */
    public fun selected(belt: Belt, frameValue: Int): Int? {
        val v = shown(frameValue)
        return if (belt == Belt.MOVING) v else null
    }

    public companion object {
        public const val PENDING_MS: Long = 2_000
    }
}
