package io.github.lakie.treadmill.link

/**
 * Арбітр джерел керування (ADR 0001, Р3a).
 * - KEYPAD > LOCAL_UI > PROGRAM = EXTERNAL; ручна зміна (кнопки або екран) ставить
 *   автоматичне джерело на паузу, повернення — явною дією ([resume]).
 * - PROGRAM і EXTERNAL одночасно не активні: перше, що почало керувати, тримає керування до [release].
 * - Ручна зміна ставить PROGRAM на паузу, лише якщо вона керує **цією віссю** ([axes]): START дає
 *   обидві осі, SET_SPEED — швидкість, SET_INCLINE — нахил. Віртуальний маршрут керує лише нахилом,
 *   тож людина вільно міняє швидкість, а зміна нахилу ставить маршрут на паузу. Сторонній
 *   застосунок завжди має обидві осі: будь-яка ручна зміна — пауза, як і раніше (docs/dev/service.md).
 * - STOP дозволено лише людині (LOCAL_UI) і сторонньому застосунку з дозволом «керування».
 *   Програма тренування STOP не шле (Р1).
 */
internal class Arbiter(private val policy: ExternalPolicy, initial: ArbiterState = ArbiterState.FRESH) {
    var automatic: ControlSource? = initial.automatic
        private set
    var paused: Boolean = initial.automatic != null && initial.paused
        private set

    /** Осі, якими автоматичне джерело керувало відтоді, як стало автоматичним. */
    var axes: Set<Axis> = if (initial.automatic != null) initial.axes else emptySet()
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

    /**
     * Викликати після [authorize] = ACCEPTED, коли команду поставлено в чергу. [axis] — вісь
     * команди CONTROL (null — обидві: START чи невідомо).
     */
    fun onAccepted(source: ControlSource, action: Action, axis: Axis? = null) {
        // Сторонній застосунок — як і раніше: будь-яка ручна зміна ставить його на паузу (осі не
        // звужуємо, QaArbiterAndGateTest). Осі звужуються лише для нашої програми (маршрут — нахил).
        val touched = if (action == Action.START || axis == null || source is ControlSource.External) Axis.ALL else setOf(axis)
        if (source.isAutomatic) {
            if (automatic != source) axes = emptySet()
            automatic = source
            if (action != Action.STOP) axes = axes + touched
        } else if (source == ControlSource.LocalUi && action != Action.STOP) {
            onManual(touched)
        }
    }

    /**
     * Ручне втручання (кнопки клавіатури або наш екран) по осях [changed]. Пауза — лише якщо
     * автоматичне джерело керує хоч однією з них.
     */
    fun onManual(changed: Set<Axis> = Axis.ALL) {
        if (automatic != null && changed.any { it in axes }) paused = true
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
            axes = emptySet()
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
    /** Осі автоматичного джерела; за замовчуванням обидві — як до появи осей (найобережніше). */
    val axes: Set<Axis> = Axis.ALL,
) {
    public companion object {
        /** Перший лінк у тестах і бібліотеці: без утримання. Сервіс завжди починає з [RESTART]. */
        public val FRESH: ArbiterState = ArbiterState(null, paused = false, hold = false)

        /** Новий процес сервісу: що з полотном — невідомо, всі автоматичні джерела утримуються. */
        public val RESTART: ArbiterState = ArbiterState(null, paused = false, hold = true)
    }
}

/** Вісь керування доріжкою. */
public enum class Axis {
    SPEED,
    INCLINE,
    ;

    public companion object {
        public val ALL: Set<Axis> = setOf(SPEED, INCLINE)
    }
}
