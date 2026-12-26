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
    val automaticPaused: Boolean,
    val startSequence: StartSequenceState,
    /** Ключ вийнято в поточному спокої: старт від сторонніх заборонено до наступного запуску полотна. */
    val keyRemovedSinceIdle: Boolean,
    val closed: Boolean,
    /** Чи можна зараз ставити оновлення (Р7.4). */
    val safeForUpdate: Boolean,
)

/** Таймаути лінку. */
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
    /** Скільки після нашого STOP подія 63/02 вважається нашою, а не кнопкою. */
    val stopAttributionMs: Long = 3_000,
    /** Мінімальний спокій перед оновленням (Р7.4). */
    val idleForUpdateMs: Long = 3_000,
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
