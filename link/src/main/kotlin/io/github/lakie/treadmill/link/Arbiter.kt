package io.github.lakie.treadmill.link

/**
 * Арбітр джерел керування (ADR 0001, Р3a).
 * - KEYPAD > LOCAL_UI > PROGRAM = EXTERNAL; ручна зміна (кнопки або екран) ставить
 *   автоматичне джерело на паузу, повернення — явною дією ([resume]).
 * - PROGRAM і EXTERNAL одночасно не активні: перше, що почало керувати, тримає керування до [release].
 * - STOP дозволено лише людині (LOCAL_UI) і сторонньому застосунку з дозволом «керування».
 *   Програма тренування STOP не шле (Р1).
 */
internal class Arbiter(private val policy: ExternalPolicy) {
    var automatic: ControlSource? = null
        private set
    var paused: Boolean = false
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
        return true
    }

    /** Джерело зникло: команди від нього більше не приймаються. Полотно лишається як було. */
    fun release(source: ControlSource) {
        if (source == automatic) {
            automatic = null
            paused = false
        }
    }
}
