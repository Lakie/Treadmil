package io.github.lakie.treadmill.link

/**
 * Дистанція сесії, коли пульт її не дає. R804 з консоллю на лінку шле в b13/b14 нуль (збірки 1157
 * і 1161, `docs/hardware/console-r804/tablet-run-2026-12-28/`). Час і калорії при цьому йдуть.
 * Зрідка в b13/b14 проскакує одиночне `1` (гальмування в 1161).
 *
 * Інтегруємо підтверджену швидкість (після фільтра хибних кадрів) за часом **кожного** кадру,
 * лише в MOVING. Проміжок між кадрами довший за [MAX_GAP_NANOS] (обрив лінку) не рахується.
 * Гальмування, відлік і спокій не додають.
 *
 * Дані пульта беремо, лише коли він дає ненульову дистанцію [TRUST_FRAMES] кадрів поспіль (≈ 1 с).
 * Одиночний сплеск ігнорується. У 1161 саме він заморожував лічильник на 0,01 км без «≈».
 * Значення монотонне: у режимі пульта додаються прирости пульта, в режимі оцінки — прирости
 * інтегрування. Стрибків назад немає (`SessionRecorder`, сегменти програм за дистанцією).
 * Оцінка вмикається, коли без даних пульта набігло ≥ [DECIDE_METERS]: на стартових 0,3 км/год
 * справний пульт законно показує 0 перші секунди.
 *
 * Нова сесія починається з відліку старту. Після стопу значення лишається підсумком до наступного
 * старту. Лише рахує, нічого не шле.
 */
public class DistanceEstimator {
    private var lastAt: Long? = null
    private var lastSpeed = 0
    private var lastMotion = Motion.UNKNOWN

    private var effective = 0.0
    private var pending = 0.0
    private var nonZeroRun = 0
    private var lastReported = -1
    private var keypadMode = false
    private var everKeypad = false
    private var everEstimated = false
    private var estimatedMode = false

    /** Дистанція для всіх споживачів, м. */
    public val meters: Int get() = effective.toInt()

    /** Дистанцію рахує планшет (пульт її не дає). */
    public val estimated: Boolean get() = estimatedMode

    /**
     * Кадр стану: [speedTenthsKmh] — підтверджена швидкість, [reportedMeters] — дистанція з кадру
     * пульта (b13/b14).
     */
    public fun onFrame(atNanos: Long, motion: Motion, speedTenthsKmh: Int, reportedMeters: Int) {
        if (motion == Motion.COUNTDOWN && lastMotion != Motion.COUNTDOWN) reset()
        var step = 0.0
        val prev = lastAt
        if (prev != null && lastMotion == Motion.MOVING && motion == Motion.MOVING) {
            val dt = atNanos - prev
            if (dt in 1..MAX_GAP_NANOS) step = lastSpeed / 36.0 * dt / NANOS_PER_SECOND
        }
        lastAt = atNanos
        lastSpeed = speedTenthsKmh.coerceAtLeast(0)
        lastMotion = motion

        nonZeroRun = if (reportedMeters > 0) nonZeroRun + 1 else 0
        if (nonZeroRun >= TRUST_FRAMES) {
            if (!keypadMode) {
                // Пульт від самого старту — береться як є; інакше дописуємо оцінку проміжку.
                if (!everKeypad && !everEstimated) effective = maxOf(effective, reportedMeters.toDouble()) else effective += pending
                pending = 0.0
                keypadMode = true
                everKeypad = true
                estimatedMode = false
            } else {
                val delta = reportedMeters - lastReported
                // Прирости пульта; переповнення 25 599 → 0 і стрибки — не довіряємо, рахуємо інтегруванням.
                effective += if (delta in 0..MAX_KEYPAD_STEP) delta.toDouble() else step
            }
            lastReported = reportedMeters
            return
        }
        keypadMode = false
        if (estimatedMode) {
            effective += step
            return
        }
        pending += step
        if (pending >= DECIDE_METERS) {
            effective += pending
            pending = 0.0
            estimatedMode = true
            everEstimated = true
        }
    }

    private fun reset() {
        effective = 0.0
        pending = 0.0
        nonZeroRun = 0
        lastReported = -1
        keypadMode = false
        everKeypad = false
        everEstimated = false
        estimatedMode = false
    }

    public companion object {
        /** Скільки має набігти без даних пульта, щоб вирішити «пульт дистанції не дає», м. */
        public const val DECIDE_METERS: Double = 5.0

        /** Скільки кадрів поспіль пульт має давати ненульову дистанцію, щоб їй вірити (≈ 1 с). */
        public const val TRUST_FRAMES: Int = 8

        /** Найбільший правдоподібний приріст дистанції пульта за кадр, м (22 км/год ≈ 0,7 м за 120 мс). */
        public const val MAX_KEYPAD_STEP: Int = 5

        /** Кадри йдуть кожні ~120 мс; довший проміжок — обрив, не рахуємо. */
        public const val MAX_GAP_NANOS: Long = 1_000_000_000L
        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
