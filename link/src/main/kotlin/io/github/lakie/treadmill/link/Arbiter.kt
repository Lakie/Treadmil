package io.github.lakie.treadmill.link

/**
 * Арбітр джерел керування (ADR 0001, Р3a).
 * - KEYPAD > LOCAL_UI > PROGRAM = EXTERNAL; ручна зміна (кнопки або екран) ставить
 *   автоматичне джерело на паузу, повернення — явною дією ([resume]).
 * - PROGRAM і EXTERNAL одночасно не активні: перше, що почало керувати, тримає керування до [release].
 * - STOP дозволено лише людині (LOCAL_UI) і сторонньому застосунку з дозволом «керування».
 *   Програма тренування STOP не шле (Р1).
 */
internal class Arbiter(private val policy: ExternalPolicy, initial: ArbiterState = ArbiterState.FRESH) {
    var automatic: ControlSource? = initial.automatic
        private set
    var paused: Boolean = initial.automatic != null && initial.paused
        private set

    /**
     * Утримання **всіх** автоматичних джерел (зокрема тих, що ще не керували): новий лінк після
     * перевідкриття порту чи рестарту сервісу не знає, що з полотном. Знімається явним
     * [resumeAll] від людини або першим кадром спокою ([onIdleSeen]).
     */
    var hold: Boolean = initial.hold
        private set

    enum class Action { CONTROL, START, STOP }

    fun authorize(source: ControlSource, action: Action): CommandResult {
        when (source) {
            ControlSource.Keypad -> return CommandResult.REJECTED_NOT_ALLOWED
            ControlSource.LocalUi -> return CommandResult.ACCEPTED
            ControlSource.Program -> if (action == Action.STOP) return CommandResult.REJECTED_NOT_ALLOWED
            is ControlSource.External -> {
                val allowed = when (action) {
                    Action.START -> policy.canStart(source.packageName)
                    Action.CONTROL, Action.STOP -> policy.canControl(source.packageName)
                }
                if (!allowed) return CommandResult.REJECTED_NOT_ALLOWED
            }
        }
        if (hold && action != Action.STOP) return CommandResult.REJECTED_PAUSED
        val current = automatic
        return when {
            current == null -> CommandResult.ACCEPTED
            current != source -> CommandResult.REJECTED_BUSY
            paused && action != Action.STOP -> CommandResult.REJECTED_PAUSED
            else -> CommandResult.ACCEPTED
        }
    }

    /** Викликати після [authorize] = ACCEPTED, коли команду поставлено в чергу. */
    fun onAccepted(source: ControlSource, action: Action) {
        if (source.isAutomatic) {
            automatic = source
        } else if (source == ControlSource.LocalUi && action != Action.STOP) {
            onManual()
        }
    }

    /** Ручне втручання (кнопки клавіатури або наш екран). */
    fun onManual() {
        if (automatic != null) paused = true
    }

    fun resume(source: ControlSource): Boolean {
        if (source != automatic) return false
        paused = false
        hold = false
        return true
    }

    /** Людина (UI) повертає керування автоматичним джерелам: знімає і паузу, і утримання. */
    fun resumeAll() {
        paused = false
        hold = false
    }

    /** Полотно стоїть: утримання після перевідкриття знімається (пауза після ручного втручання — ні). */
    fun onIdleSeen() {
        hold = false
    }

    /** Джерело зникло: команди від нього більше не приймаються. Полотно лишається як було. */
    fun release(source: ControlSource) {
        if (source == automatic) {
            automatic = null
            paused = false
        }
    }
}

/**
 * Стан арбітра, що переживає перевідкриття лінку: хто автоматичний, чи він на паузі після ручного
 * втручання, чи утримуються всі автоматичні джерела (новий лінк, полотно ще не бачили в спокої).
 */
public data class ArbiterState(
    val automatic: ControlSource?,
    val paused: Boolean,
    val hold: Boolean,
) {
    public companion object {
        /** Перший лінк у тестах і бібліотеці: без утримання. Сервіс завжди починає з [RESTART]. */
        public val FRESH: ArbiterState = ArbiterState(null, paused = false, hold = false)

        /** Новий процес сервісу: що з полотном — невідомо, всі автоматичні джерела утримуються. */
        public val RESTART: ArbiterState = ArbiterState(null, paused = false, hold = true)
    }
}
