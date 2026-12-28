package io.github.lakie.treadmill.console

/** Зв'язок з клавіатурою (дзеркало `TreadmillApi.CONNECTION_*`). */
public enum class LinkStatus { CONNECTED, STALE, LOST }

/** Стан полотна (дзеркало `TreadmillApi.MOTION_*`). */
public enum class Belt { IDLE, COUNTDOWN, MOVING, BRAKING, UNKNOWN }

/**
 * Стан доріжки для UI — те, що приходить з `ITreadmill` (`TreadmillState`), без Android-типів.
 * Первинне джерело — кадри клавіатури: екран показує доріжку, а не власні очікування.
 */
public data class Telemetry(
    val link: LinkStatus,
    val belt: Belt,
    val hasStatus: Boolean = true,
    /** Під час відліку тут цифра 3-2-1 (b3), а не швидкість. */
    val speedTenthsKmh: Int = 0,
    val inclinePercent: Int = 0,
    val elapsedSeconds: Int = 0,
    /** Дистанція сесії — з пульта або оцінка `:link`, якщо пульт її не дає ([distanceEstimated]). */
    val distanceMeters: Int = 0,
    val heartRateBpm: Int = 0,
    val caloriesKcal: Int = 0,
    val eventCode: Int = 0,
    /** Пакет стороннього застосунку чи `program`, що зараз керує автоматично. */
    val automaticSource: String? = null,
    val automaticPaused: Boolean = false,
    /** Іде послідовність старту `start(…)` від когось (Р3a). */
    val startSequenceActive: Boolean = false,
    val keyRemovedSinceIdle: Boolean = false,
    val safeForUpdate: Boolean = false,
    /** [distanceMeters] рахує планшет (пульт R804 дистанції не дає) — на екрані з «≈». */
    val distanceEstimated: Boolean = false,
) {
    val moving: Boolean get() = belt == Belt.MOVING || belt == Belt.BRAKING

    /** Цифра відліку 3-2-1 з b3, або null поза відліком. */
    val countdownDigit: Int? get() = if (belt == Belt.COUNTDOWN && speedTenthsKmh in 1..3) speedTenthsKmh else null

    public companion object {
        public const val EVENT_START: Int = 0x01
        public const val EVENT_STOP: Int = 0x02
        public const val EVENT_KEY_REMOVED: Int = 0x05
        public const val EVENT_BRAKING: Int = 0x63

        public val UNKNOWN: Telemetry = Telemetry(LinkStatus.LOST, Belt.UNKNOWN, hasStatus = false)
    }
}

/**
 * Команди доріжці від людини — через `ITreadmill` з роллю UI. Повертають код `TreadmillApi.RESULT_*`.
 * STOP тут навмисно немає: він живе в `:app` (`ConsoleRuntime.stop(HumanTap)`) і вимагає доказу
 * дотику людини, який можна отримати лише в обробнику натискання кнопки (інваріант Р1).
 */
public interface TreadmillPort {
    public fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int

    /**
     * Лише для сумісності з наявними тестами-портами: [ConsoleController] його не викликає, а порт
     * консолі в `:app` його не перевизначає — до доріжки цей шлях не веде. Повертає «не дозволено» (7).
     */
    public fun stop(): Int = NOT_ALLOWED
    public fun setSpeed(speedTenthsKmh: Int): Int
    public fun setIncline(inclinePercent: Int): Int

    public companion object {
        /** `TreadmillApi.RESULT_NOT_ALLOWED`. */
        public const val NOT_ALLOWED: Int = 7
    }
}
