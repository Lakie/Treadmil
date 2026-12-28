package io.github.lakie.treadmill.export

/**
 * Чи можна вірити настінному годиннику (docs/dev/clock.md). У R804 немає батарейки годинника:
 * після ввімкнення з розетки там 2011-01-01 14:00, доки Android не візьме час з мережі.
 *
 * Час невалідний, якщо він раніше за [MIN_VALID_MILLIS] (1 січня 2026, UTC; збірок раніше не
 * було) чи за [notBefore] (наприклад, час збірки), або неправдоподібно далеко в майбутньому
 * (≥ [MAX_VALID_MILLIS]). Валідним він стає, коли годинник стрибнув уперед у ці межі.
 */
public object ClockSanity {
    /** 2026-01-01T00:00:00Z. */
    public const val MIN_VALID_MILLIS: Long = 1_767_225_600_000L

    /** 2100-01-01T00:00:00Z: далі — збій, а не мережевий час. */
    public const val MAX_VALID_MILLIS: Long = 4_102_444_800_000L

    public fun isValid(wallMillis: Long, notBefore: Long = 0L): Boolean =
        wallMillis >= maxOf(MIN_VALID_MILLIS, notBefore) && wallMillis < MAX_VALID_MILLIS
}

/**
 * Настінний час із монотонного (`SystemClock.elapsedRealtime`, не стрибає й не скидається до
 * перезавантаження). Поки годинник невалідний, [wallAt] повертає null; щойно став валідним —
 * перераховує будь-яку монотонну мітку цього завантаження в настінний час.
 */
public class WallClock(
    private val wall: () -> Long,
    private val monotonic: () -> Long,
    private val notBefore: Long = 0L,
) {
    public val isValid: Boolean get() = ClockSanity.isValid(wall(), notBefore)

    /** Настінний час для монотонної мітки [monoMillis] (того самого завантаження) або null. */
    public fun wallAt(monoMillis: Long): Long? {
        val w = wall()
        if (!ClockSanity.isValid(w, notBefore)) return null
        val m = monotonic()
        if (monoMillis > m) return null
        return w - (m - monoMillis)
    }

    public fun monoNow(): Long = monotonic()
}
