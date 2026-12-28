package io.github.lakie.treadmill.link

/**
 * Дистанція сесії, коли пульт її не дає (R804, збірка 1157: 9 хв на 4,0 км/год — у кадрі b13/b14
 * весь час 0, хоча час і калорії йдуть; `docs/hardware/console-r804/tablet-run-2026-12-28/`).
 *
 * Інтегруємо підтверджену швидкість (після фільтра хибних кадрів) за часом кадрів, **лише в
 * MOVING**. Проміжок між кадрами довший за [MAX_GAP_NANOS] (обрив лінку, пауза кадрів) не
 * рахується — що було з полотном, невідомо. Гальмування, відлік і спокій не додають.
 *
 * Перехід на оцінку — коли пульт показує 0, а оцінка вже ≥ [DECIDE_METERS] (на стартових 0,3 км/год
 * пульт законно показує 0 перші ~12 с). Якщо дані пульта з'являться пізніше — далі йдемо за ними
 * без стрибка назад: значення монотонне (`SessionRecorder`, сегменти програм за дистанцією).
 *
 * Нова сесія — з відліку старту; після стопу значення лишається як підсумок
 * до наступного старту (як дистанція на пульті). Лише рахує — нічого не шле.
 */
public class DistanceEstimator {
    private var estimate = 0.0
    private var lastAt: Long? = null
    private var lastSpeed = 0
    private var lastMotion = Motion.UNKNOWN
    private var estimatedMode = false
    private var offset = 0
    private var effective = 0

    /** Дистанція для всіх споживачів, м. */
    public val meters: Int get() = effective

    /** Дистанцію рахує планшет (пульт її не дає). */
    public val estimated: Boolean get() = estimatedMode

    /**
     * Кадр стану: [speedTenthsKmh] — підтверджена швидкість, [reportedMeters] — дистанція з кадру
     * пульта (b13/b14).
     */
    public fun onFrame(atNanos: Long, motion: Motion, speedTenthsKmh: Int, reportedMeters: Int) {
        // Лише відлік старту: одиночний кадр «спокою» посеред бігу (BUG-16) не обнуляє дистанцію.
        if (motion == Motion.COUNTDOWN && lastMotion != Motion.COUNTDOWN) reset()
        val prev = lastAt
        if (prev != null && lastMotion == Motion.MOVING && motion == Motion.MOVING) {
            val dt = atNanos - prev
            if (dt in 1..MAX_GAP_NANOS) estimate += lastSpeed / 36.0 * dt / NANOS_PER_SECOND
        }
        lastAt = atNanos
        lastSpeed = speedTenthsKmh.coerceAtLeast(0)
        lastMotion = motion

        if (reportedMeters > 0) {
            // Пульт дає дистанцію: за нею, без стрибка назад після оцінки.
            if (estimatedMode) {
                offset = (effective - reportedMeters).coerceAtLeast(0)
                estimatedMode = false
            }
            effective = maxOf(effective, reportedMeters + offset)
            return
        }
        if (!estimatedMode && offset == 0 && estimate >= DECIDE_METERS) estimatedMode = true
        if (estimatedMode) effective = maxOf(effective, estimate.toInt())
    }

    private fun reset() {
        estimate = 0.0
        estimatedMode = false
        offset = 0
        effective = 0
    }

    public companion object {
        /** Скільки має набігти оцінкою при нулі від пульта, щоб вирішити «пульт дистанції не дає». */
        public const val DECIDE_METERS: Double = 5.0

        /** Кадри йдуть кожні ~120 мс; довший проміжок — обрив, не рахуємо. */
        public const val MAX_GAP_NANOS: Long = 1_000_000_000L
        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
