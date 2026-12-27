package io.github.lakie.treadmill.console

/**
 * Дії людини з екрана консолі й тонкої панелі → `ITreadmill` (роль UI).
 *
 * **Інваріант (Р1):** STOP іде лише з [stop] — кнопки «Стоп» і «Скасувати» (відлік, банер старту
 * стороннього застосунку). Події життєвого циклу — закриття екрана, вихід у HOME, перехід у чужий
 * застосунок, оновлення, падіння — **нічого не шлють**; для них навмисно є порожні методи, щоб
 * тест міг це перевірити.
 */
public class ConsoleController(
    private val port: TreadmillPort,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var telemetry = Telemetry.UNKNOWN
    private var pendingSpeed: Int? = null
    private var pendingSpeedAt = 0L
    private var pendingIncline: Int? = null
    private var pendingInclineAt = 0L

    public fun onTelemetry(t: Telemetry) {
        telemetry = t
    }

    /** «Старт» (лаунчер, панель) або швидкий старт: START → відлік → швидкість і нахил (Р3a). */
    public fun start(quick: QuickStart? = null): Int = port.start(quick?.speedTenthsKmh ?: 0, quick?.inclinePercent ?: 0)

    /** «Стоп» або «Скасувати» — явна дія людини. Єдиний шлях до STOP з UI. */
    public fun stop(): Int = port.stop()

    public fun speedPreset(tenthsKmh: Int): Int = requestSpeed(tenthsKmh)

    /** −/+ швидкості: від останньої запитаної (якщо доріжка ще не показала її), інакше від поточної. */
    public fun speedStep(deltaTenths: Int): Int = requestSpeed(currentSpeedTarget() + deltaTenths)

    public fun inclinePreset(percent: Int): Int = requestIncline(percent)

    public fun inclineStep(delta: Int): Int = requestIncline(currentInclineTarget() + delta)

    /** Окрема «0» для нахилу (A2). */
    public fun inclineZero(): Int = requestIncline(0)

    // ---- Життєвий цикл: нічого не шлемо (полотно лишається як було).
    public fun onScreenHidden(): Unit = Unit
    public fun onHomePressed(): Unit = Unit
    public fun onExternalAppOpened(): Unit = Unit
    public fun onUpdateStarting(): Unit = Unit
    public fun onClosed(): Unit = Unit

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

    private fun currentInclineTarget(): Int {
        val p = pendingIncline
        return if (p != null && clock() - pendingInclineAt < PENDING_MS && p != telemetry.inclinePercent) p else telemetry.inclinePercent
    }

    public companion object {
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
    public fun model(t: Telemetry): PanelModel {
        val running = t.belt == Belt.MOVING || t.belt == Belt.COUNTDOWN || t.belt == Belt.BRAKING
        val connected = t.link == LinkStatus.CONNECTED
        return PanelModel(
            // Без зв'язку «Стоп» лишається: людина могла бігти, а STOP піде, щойно лінк оживе.
            primary = if (running || (!connected && t.hasStatus)) PanelPrimary.STOP else PanelPrimary.START,
            speed = if (t.belt == Belt.COUNTDOWN) "0,0" else Format.speed(t.speedTenthsKmh),
            incline = t.inclinePercent.toString(),
            time = Format.duration(t.elapsedSeconds),
            distance = Format.distanceKm(t.distanceMeters),
            heartRate = Format.heartRate(t.heartRateBpm),
            countdownDigit = t.countdownDigit,
            brakingText = if (t.belt == Belt.BRAKING) "Зупиняємось… ${Format.speed(t.speedTenthsKmh)} км/год · тримайтеся за поручні" else null,
            staleBanner = !connected,
            controlsEnabled = connected && t.belt == Belt.MOVING,
        )
    }
}
