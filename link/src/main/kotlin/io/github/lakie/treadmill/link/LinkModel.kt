package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.KeypadStatus

/** Стан зв'язку з клавіатурою за часом останнього валідного кадру. */
public enum class Connection {
    /** Валідні кадри йдуть. */
    CONNECTED,

    /** Кадрів немає довше [LinkConfig.staleAfterMs]. */
    STALE,

    /** Кадрів немає довше [LinkConfig.lostAfterMs] або ще не було зовсім. */
    LOST,
}

/** Похідний стан полотна (ADR 0001, Р3). */
public enum class Motion {
    IDLE,

    /** Відлік 3-2-1 після старту. */
    COUNTDOWN,
    MOVING,

    /** Гальмування після стопу (подія 63). */
    BRAKING,

    /** Невідомо: зв'язку немає або ще не було кадрів. */
    UNKNOWN,
}

/** Джерело керування (Р3a). Пріоритет: KEYPAD > LOCAL_UI > PROGRAM = EXTERNAL. */
public sealed class ControlSource {
    /** Фізичні кнопки — видно лише як зміну стану в кадрах. */
    public data object Keypad : ControlSource()

    /** Наш екран і оверлей — дії людини. */
    public data object LocalUi : ControlSource()

    /** Програма тренування. */
    public data object Program : ControlSource()

    /** Сторонній застосунок через сервіс. */
    public data class External(val packageName: String) : ControlSource()

    internal val isAutomatic: Boolean get() = this is Program || this is External
}

/** Результат запиту на керування. Жоден результат, крім [ACCEPTED], не надсилає кадрів. */
public enum class CommandResult {
    ACCEPTED,
    REJECTED_NO_LINK,
    REJECTED_NOT_IDLE,
    REJECTED_NOT_MOVING,
    REJECTED_KEY_REMOVED,

    /** Інше автоматичне джерело вже керує. */
    REJECTED_BUSY,

    /** Джерело на паузі після ручного втручання; повернення — [TreadmillLink.resume]. */
    REJECTED_PAUSED,

    /** Джерелу ця дія не дозволена (наприклад, STOP від програми). */
    REJECTED_NOT_ALLOWED,

    /** Лінк закрито ([TreadmillLink.prepareForUpdate] або [TreadmillLink.close]). */
    REJECTED_CLOSED,

    /** Ліміт профілю: обрізане значення не вище за поточне — нічого не шлемо (див. `TreadmillLink.setIncline`). */
    REJECTED_PROFILE_LIMIT,
}

/** Стан послідовності старту `start(targetSpeed, targetIncline)` (Р3a). */
public enum class StartPhase { NONE, STARTING, COUNTDOWN, SETTING_SPEED, SETTING_INCLINE, DONE, ABORTED }

public enum class AbortReason { NONE, KEYPAD, STOP_REQUESTED, LINK_LOST, TIMEOUT, CLOSED, SUPERSEDED, KEY_REMOVED }

public data class StartSequenceState(
    val phase: StartPhase,
    val source: ControlSource?,
    val targetSpeedTenthsKmh: Int,
    val targetInclinePercent: Int,
    val abortReason: AbortReason = AbortReason.NONE,
) {
    val isActive: Boolean get() = phase in ACTIVE

    internal companion object {
        val NONE = StartSequenceState(StartPhase.NONE, null, 0, 0)
        val ACTIVE = setOf(StartPhase.STARTING, StartPhase.COUNTDOWN, StartPhase.SETTING_SPEED, StartPhase.SETTING_INCLINE)
    }
}

/** Знімок стану лінку для UI, сервісу й `:updater`. */
public data class LinkSnapshot(
    val connection: Connection,
    val motion: Motion,
    val status: KeypadStatus?,
    /** Активне автоматичне джерело (програма або сторонній застосунок), якщо є. */
    val automaticSource: ControlSource?,
    /** Автоматичне джерело на паузі після ручного втручання **або** діє утримання [automaticHold]. */
    val automaticPaused: Boolean,
    val startSequence: StartSequenceState,
    /** Ключ вийнято в поточному спокої: старт від сторонніх заборонено до наступного запуску полотна. */
    val keyRemovedSinceIdle: Boolean,
    val closed: Boolean,
    /** Чи можна зараз ставити оновлення (Р7.4). */
    val safeForUpdate: Boolean,
    /** Новий лінк ще не бачив полотно в спокої: усі автоматичні джерела утримуються до спокою або `resume` людини. */
    val automaticHold: Boolean = false,
    /** Полотно стоїть щонайменше [LinkConfig.idleSettleMs]: лише тоді знімається утримання й показуються відкладені згоди. */
    val idleSettled: Boolean = false,
    /** Дистанція сесії, м: з кадру пульта або оцінка ([DistanceEstimator]) — єдине джерело для всіх. */
    val distanceMeters: Int = status?.distanceMeters ?: 0,
    /** [distanceMeters] рахує планшет: пульт дистанції не дає. */
    val distanceEstimated: Boolean = false,
)

/**
 * Скільки кадрів шле команда (ADR 0001, Р3a).
 * @property frames кадрів поспіль одразу;
 * @property retriesIfNoEcho скільки разів повторити, якщо за [LinkConfig.echoWaitMs] від клавіатури
 *   не прийшло луни (для START — подія 01 або будь-яка подія клавіатури; для STOP — 02/63/05).
 *   Для SET_SPEED/SET_INCLINE луни немає, повтори не застосовуються.
 */
public data class CommandRepeat(val frames: Int, val retriesIfNoEcho: Int = 0) {
    init {
        require(frames in 1..MAX_FRAMES && retriesIfNoEcho in 0..MAX_FRAMES) { "некоректний повтор: $this" }
    }

    private companion object {
        const val MAX_FRAMES = 5
    }
}

/** Таймаути лінку і політика повторів команд. */
public data class LinkConfig(
    val txPeriodMs: Long = 200,
    val staleAfterMs: Long = 500,
    val lostAfterMs: Long = 3_000,
    /** Скільки чекати відлуння START (подія 01 / відлік). */
    val startAckTimeoutMs: Long = 2_500,
    /** Скільки може тривати відлік. */
    val countdownTimeoutMs: Long = 8_000,
    /** Скільки чекати, поки клавіатура покаже задану швидкість чи нахил. */
    val commandConfirmTimeoutMs: Long = 2_000,
    /**
     * Найдовше, скільки після нашого STOP події 63/02 вважаються нашими. Атрибуція закінчується
     * раніше — з подією 02 або спокоєм полотна; гальмування з 22 км/год триває ~26 с.
     */
    val stopAttributionMaxMs: Long = 60_000,
    /** Мінімальний спокій перед оновленням (Р7.4). */
    val idleForUpdateMs: Long = 3_000,
    /** Скільки спокою після переходу в IDLE без гальмування (одиночний кадр зі швидкістю 0) потрібно, щоб зняти утримання й відкрити відкладені згоди (BUG-16). */
    val idleSettleMs: Long = 1_000,
    /** Скільки чекати луни перед повтором START/STOP. */
    val echoWaitMs: Long = 400,
    /**
     * Найбільший розрив між кадрами клавіатури після START, за якого відсутність луни ще означає
     * «не почула». Довший розрив (тиша, затримка потоку читання) — повтору START немає (BUG-11).
     */
    val echoMaxGapMs: Long = 300,
    /**
     * START — 1 кадр і повтор лише без луни: другий START після фізичного Стопу міг би знову
     * запустити полотно. STOP — так само: два кадри STOP клавіатура може прийняти за два
     * натискання (скидання підсумку). Остаточні значення — після перевірки на доріжці (HIL).
     */
    val startRepeat: CommandRepeat = CommandRepeat(frames = 1, retriesIfNoEcho = 1),
    val stopRepeat: CommandRepeat = CommandRepeat(frames = 1, retriesIfNoEcho = 1),
    /** SET_SPEED/SET_INCLINE — 2 кадри, як перевірено tx.sh. */
    val setRepeat: CommandRepeat = CommandRepeat(frames = 2),
) {
    init {
        require(txPeriodMs > 0 && staleAfterMs in 1 until lostAfterMs) { "некоректні таймаути: $this" }
    }
}

/** Політика для сторонніх застосунків (видача дозволів — справа сервісу, Р3a). */
public interface ExternalPolicy {
    /** Дозвіл «керування»: швидкість, нахил, STOP. */
    public fun canControl(packageName: String): Boolean

    /** Дозвіл «запуск»: START. */
    public fun canStart(packageName: String): Boolean

    public companion object {
        /** Нікому нічого не дозволено — значення за замовчуванням. */
        public val DENY_ALL: ExternalPolicy = object : ExternalPolicy {
            override fun canControl(packageName: String): Boolean = false
            override fun canStart(packageName: String): Boolean = false
        }
    }
}
