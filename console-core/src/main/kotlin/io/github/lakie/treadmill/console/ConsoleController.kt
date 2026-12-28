package io.github.lakie.treadmill.console

/**
 * Дії людини з екрана консолі й тонкої панелі → `ITreadmill` (роль UI): старт, швидкість, нахил.
 * Кожен виклик — рівно одна команда; сам контролер нічого не шле (ні на кадр стану, ні на
 * події життєвого циклу).
 *
 * **STOP тут немає** (інваріант Р1): він у `:app` — `ConsoleRuntime.stop(HumanTap)`, а `HumanTap`
 * створюється лише в обробнику натискання кнопки.
 */
public class ConsoleController(
    private val port: TreadmillPort,
    /** Монотонний годинник, мс: блок START і «запитана» швидкість не залежать від зміни часу на планшеті. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var telemetry = Telemetry.UNKNOWN
    private var pendingSpeed: Int? = null
    private var pendingSpeedAt = 0L
    private var pendingIncline: Int? = null
    private var pendingInclineAt = 0L

    private var lastRunningAt: Long? = null

    public fun onTelemetry(t: Telemetry) {
        telemetry = t
        if (t.belt == Belt.MOVING || t.belt == Belt.COUNTDOWN || t.belt == Belt.BRAKING) lastRunningAt = clock()
    }

    /**
     * «Старт» (лаунчер, панель, «Нове тренування») або швидкий старт: START → відлік → швидкість і
     * нахил (Р3a). Протягом [START_AFTER_IDLE_MS] після останнього кадру руху START не шлемо
     * (повертаємо `RESULT_NOT_IDLE` = 2): повторний нервовий дотик після «Стоп» не рушить полотно (BUG-20).
     */
    public fun start(quick: QuickStart? = null): Int {
        val last = lastRunningAt
        if (last != null && clock() - last < START_AFTER_IDLE_MS) return RESULT_NOT_IDLE
        return port.start(quick?.speedTenthsKmh ?: 0, quick?.inclinePercent ?: 0)
    }

    public fun speedPreset(tenthsKmh: Int): Int = requestSpeed(tenthsKmh)

    /** −/+ швидкості: від останньої запитаної (якщо доріжка ще не показала її), інакше від поточної. */
    public fun speedStep(deltaTenths: Int): Int = requestSpeed(stepBase(currentSpeedTarget(), telemetry.speedTenthsKmh, deltaTenths) + deltaTenths)

    public fun inclinePreset(percent: Int): Int = requestIncline(percent)

    public fun inclineStep(delta: Int): Int = requestIncline(stepBase(currentInclineTarget(), telemetry.inclinePercent, delta) + delta)

    /** Окрема «0» для нахилу (A2). */
    public fun inclineZero(): Int = requestIncline(0)

    private fun requestSpeed(value: Int): Int {
        val v = value.coerceAtLeast(0)
        pendingSpeed = v
        pendingSpeedAt = clock()
        return port.setSpeed(v)
    }

    private fun requestIncline(value: Int): Int {
        val v = value.coerceAtLeast(0)
        pendingIncline = v
        pendingInclineAt = clock()
        return port.setIncline(v)
    }

    private fun currentSpeedTarget(): Int {
        val p = pendingSpeed
        return if (p != null && clock() - pendingSpeedAt < PENDING_MS && p != telemetry.speedTenthsKmh) p else telemetry.speedTenthsKmh
    }

    /**
     * Від якого значення крокувати. Запитане, але не досягнуте значення по інший бік від кроку
     * (наприклад, `+` вперся в ліміт профілю, і лінк обрізав) скидається — `−` одразу зменшує те,
     * що показує доріжка (BUG-21).
     */
    private fun stepBase(target: Int, actual: Int, delta: Int): Int =
        if ((delta < 0 && target > actual) || (delta > 0 && target < actual)) actual else target

    private fun currentInclineTarget(): Int {
        val p = pendingIncline
        return if (p != null && clock() - pendingInclineAt < PENDING_MS && p != telemetry.inclinePercent) p else telemetry.inclinePercent
    }

    public companion object {
        public const val START_AFTER_IDLE_MS: Long = PanelLogic.START_AFTER_IDLE_MS

        /** `TreadmillApi.RESULT_NOT_IDLE`. */
        public const val RESULT_NOT_IDLE: Int = 2

        /** Пресети — точно як на фізичній панелі (рішення замовника). */
        public val SPEED_PRESETS: List<Int> = listOf(40, 50, 60, 80, 100)
        public val INCLINE_PRESETS: List<Int> = listOf(3, 6, 9)
        public const val SPEED_STEP: Int = 1
        private const val PENDING_MS = 2_000L
    }
}

/** Прапорці можливостей v1. */
public data class Features(
    /** PAUSE (3) на доріжці не перевірено — кнопка «Пауза» прихована (5.13). */
    val pauseEnabled: Boolean = false,
    /** Режим компаньйона (Р14.3): плитка й `CompanionStream` у центральному вікні. */
    val companionEnabled: Boolean = false,
)

/** Головна кнопка тонкої панелі: без тренування «Стоп» стає «Старт» (5.8). */
public enum class PanelPrimary { STOP, START }

/** Що показує тонка панель поверх нативного застосунку (5.8). */
public data class PanelModel(
    val primary: PanelPrimary,
    val speed: String,
    val incline: String,
    val time: String,
    val distance: String,
    val heartRate: String,
    /** Цифра відліку поверх застосунку (шар alpha ≤ 0,8, без дотиків). */
    val countdownDigit: Int?,
    /** «Зупиняємось… 4,1 км/год · тримайтеся за поручні». */
    val brakingText: String?,
    val staleBanner: Boolean,
    /** Керування швидкістю доступне (полотно рухається і є зв'язок). */
    val controlsEnabled: Boolean,
)

public object PanelLogic {
    /** Скільки «Стоп» лишається на кнопці після останнього кадру руху (BUG-20). */
    public const val START_AFTER_IDLE_MS: Long = 2_000

    /** Годинник для тестів; монотонний, у мілісекундах. */
    @Volatile
    public var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    @Volatile
    private var lastRunningAt: Long? = null

    /**
     * Модель панелі. «Старт» з'являється не раніше ніж через [START_AFTER_IDLE_MS] спокою після
     * руху: повторний нервовий дотик «Стоп» після гальмування не шле START. Дотик виконує те, що
     * написано на кнопці (`PanelModel.primary` останньої відмальовки), а не свіжу телеметрію.
     */
    public fun model(t: Telemetry): PanelModel {
        val running = t.belt == Belt.MOVING || t.belt == Belt.COUNTDOWN || t.belt == Belt.BRAKING
        val connected = t.link == LinkStatus.CONNECTED
        val now = clock()
        if (running) lastRunningAt = now
        val settling = lastRunningAt?.let { now - it < START_AFTER_IDLE_MS } ?: false
        return PanelModel(
            // Без зв'язку «Стоп» лишається: людина могла бігти, а STOP піде, щойно лінк оживе.
            primary = if (running || settling || (!connected && t.hasStatus)) PanelPrimary.STOP else PanelPrimary.START,
            speed = if (t.belt == Belt.COUNTDOWN) "0,0" else Format.speed(t.speedTenthsKmh),
            incline = t.inclinePercent.toString(),
            time = Format.duration(t.elapsedSeconds),
            // «≈» — дистанцію рахує планшет (пульт R804 її не дає).
            distance = (if (t.distanceEstimated) "≈" else "") + Format.distanceKm(t.distanceMeters),
            heartRate = Format.heartRate(t.heartRateBpm),
            countdownDigit = t.countdownDigit,
            brakingText = if (t.belt == Belt.BRAKING) "Зупиняємось… ${Format.speed(t.speedTenthsKmh)} км/год · тримайтеся за поручні" else null,
            staleBanner = !connected,
            controlsEnabled = connected && t.belt == Belt.MOVING,
        )
    }
}

/**
 * Пояснення для «Старт»: людина завжди бачить, чому полотно не рушило (R804: без ключа «Старт»
 * мовчав). [blocker] — до команди (START не шлемо), [noMotion] — через [CHECK_AFTER_MS] після
 * прийнятого START, якщо полотно так і стоїть (клавіатура без ключа START ігнорує мовчки).
 */
public object StartFeedback {
    public const val CHECK_AFTER_MS: Long = 3_500

    public fun blocker(t: Telemetry): String? = when {
        t.link != LinkStatus.CONNECTED -> "Немає зв'язку з доріжкою — стартуйте кнопкою ▶ на панелі доріжки"
        t.belt != Belt.IDLE -> "Полотно ще рухається"
        else -> null
    }

    public fun noMotion(t: Telemetry): String? = when {
        t.belt != Belt.IDLE -> null
        t.keyRemovedSinceIdle -> "Доріжка не стартувала: вставте ключ безпеки"
        else -> "Доріжка не стартувала. Перевірте ключ безпеки й панель доріжки"
    }
}
