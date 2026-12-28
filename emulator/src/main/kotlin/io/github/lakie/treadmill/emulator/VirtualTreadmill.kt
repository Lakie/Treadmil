package io.github.lakie.treadmill.emulator

import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.CommandFrameParser
import io.github.lakie.treadmill.protocol.KeypadEvent
import io.github.lakie.treadmill.protocol.Protocol

/**
 * Віртуальна доріжка: поводиться як плата клавіатури R804 за дампами й протоколом
 * (docs/protocol/protocol.md, bodi-apk-analysis.md). Детермінована, без потоків і без
 * реального часу: час задає той, хто викликає [advanceTo].
 *
 * Що відтворено (перевірено на доріжці):
 * - кадр стану кожні [Config.framePeriodMs] мс, байти з кроком [Config.byteSpacingMs] мс;
 * - старт (кнопкою або START): подія 01, відлік 3-2-1 у b3, далі 0.3 км/год і таймер;
 *   швидкість у кадрі START ігнорується;
 * - SET_SPEED (21) — швидкість стрибком; SET_INCLINE (22) — нахил стрибком;
 * - стоп (кнопкою або STOP) під час руху: подія 63, ~4 кадри швидкість тримається, далі
 *   −0.1 км/год за кадр до 0.4 і стрибком у 0 з подією 02 (на ≤ 0.3 — одразу 02, без 63);
 *   повторний STOP (зокрема другий кадр команди STOP, якщо шлеться 2 кадри) скидає підсумок
 *   (час, дистанцію) — так поводилась доріжка з tx.sh; у спокої STOP дає 02;
 *   після стопу нахил → 0, калорії → 0;
 * - ключ вийнято: подія 05;
 * - пульс з ручок (b8) та індикатор удару (b10 = 07/00).
 *
 * Припущення (на доріжці не перевірено, позначено в коді): реакція на STOP під час відліку,
 * поведінка полотна після виймання ключа (зупинка без гальмування), межі швидкості й нахилу.
 */
public class VirtualTreadmill(startNanos: Long = 0, private val config: Config = Config()) {

    public data class Config(
        val framePeriodMs: Long = 120,
        val byteSpacingMs: Long = 5,
        /** Кадрів на кожну цифру відліку (≈ 1 с). */
        val countdownFramesPerDigit: Int = 8,
        /** Швидкість після відліку, 0.1 км/год. */
        val startSpeedTenthsKmh: Int = 3,
        val maxSpeedTenthsKmh: Int = 220,
        val maxInclinePercent: Int = 15,
        /**
         * Кнопки швидкості й нахилу дають одноразову подію в b5 (коди Bodi: 6/7 ±швидкість,
         * 8/9 ±нахил, 10 пресет швидкості, 17 пресет нахилу), зокрема під час відліку.
         * На R804 не спостерігалось — тому вимкнено за замовчуванням.
         */
        val buttonEvents: Boolean = false,
        /**
         * Дистанція в b13/b14. R804 з планшетом на лінку її не дає (збірка 1157, 28.12.2026) —
         * для перевірки оцінки дистанції в `:link`.
         */
        val reportsDistance: Boolean = true,
    ) {
        init {
            require(byteSpacingMs * Protocol.STATUS_FRAME_LENGTH < framePeriodMs) { "байти кадру не вміщаються в період" }
        }
    }

    public enum class Phase { IDLE, COUNTDOWN, RUNNING, BRAKING }

    private val parser = CommandFrameParser()
    private val pendingBytes = ArrayDeque<TimedByte>()
    private var nextFrameAt = startNanos

    public var phase: Phase = Phase.IDLE
        private set

    /** Чи пише пульт дистанцію в кадр (можна змінити посеред бігу — «дані з'явились»). */
    public var reportsDistance: Boolean = config.reportsDistance
    public var speedTenthsKmh: Int = 0
        private set
    public var inclinePercent: Int = 0
        private set
    public var keyInserted: Boolean = true
        private set
    public var heartRateBpm: Int = 0
        private set

    private var countdownFrames = 0
    private var elapsedMs = 0L
    private var distanceMeters = 0.0
    private var calories = 0.0
    private var summaryShown = false
    private var resetSummaryAfterBraking = false
    private var brakeHoldFrames = 0
    private var oneShotEvent = 0
    private var heartbeatOn = false
    private var heartbeatAccumulatorMs = 0L

    /** Усі прийняті кадри команд — для перевірок у тестах. */
    public val receivedCommands: MutableList<CommandFrame> = ArrayList()

    /** Байт стану з моментом, коли він з'являється на лінії. */
    public data class TimedByte(val atNanos: Long, val value: Byte)

    /** Генерує кадри до моменту [nowNanos] включно. */
    public fun advanceTo(nowNanos: Long) {
        while (nextFrameAt <= nowNanos) {
            val frame = stepFrame()
            for (i in frame.indices) {
                pendingBytes.addLast(TimedByte(nextFrameAt + i * config.byteSpacingMs * NANOS_PER_MS, frame[i]))
            }
            nextFrameAt += config.framePeriodMs * NANOS_PER_MS
        }
    }

    /** Віддає байти, що з'явились на лінії до [nowNanos] включно, у порядку часу. */
    public fun drain(nowNanos: Long, sink: (TimedByte) -> Unit) {
        advanceTo(nowNanos)
        while (pendingBytes.isNotEmpty() && pendingBytes.first().atNanos <= nowNanos) sink(pendingBytes.removeFirst())
    }

    /**
     * Байти від планшета (кадри команд), будь-якими шматками. Парсер команд синхронізується
     * за двома кадрами поспіль, тож перша команда після старту діє з затримкою на один кадр —
     * на справжньому лінку кадри йдуть безперервно кожні 200 мс.
     */
    public fun receive(bytes: ByteArray) {
        for (command in parser.feed(bytes)) {
            receivedCommands += command
            onCommand(command)
        }
    }

    // ---- Фізичні кнопки клавіатури ----

    public fun pressStart() {
        if (phase == Phase.IDLE && keyInserted) beginCountdown()
    }

    public fun pressStop(): Unit = stopRequested()

    public fun pressSpeedPreset(speedTenthsKmh: Int): Unit = setSpeedByButton(speedTenthsKmh, EVENT_SPEED_PRESET)

    public fun pressSpeedUp(): Unit = setSpeedByButton(speedTenthsKmh + 1, EVENT_SPEED_UP)

    public fun pressSpeedDown(): Unit = setSpeedByButton(speedTenthsKmh - 1, EVENT_SPEED_DOWN)

    public fun pressInclinePreset(percent: Int): Unit = setInclineByButton(percent, EVENT_INCLINE_PRESET)

    public fun pressInclineUp(): Unit = setInclineByButton(inclinePercent + 1, EVENT_INCLINE_UP)

    public fun pressInclineDown(): Unit = setInclineByButton(inclinePercent - 1, EVENT_INCLINE_DOWN)

    private fun setSpeedByButton(value: Int, event: Int) {
        if (config.buttonEvents && phase != Phase.IDLE) oneShotEvent = event
        if (phase == Phase.RUNNING) speedTenthsKmh = clampSpeed(value)
    }

    private fun setInclineByButton(value: Int, event: Int) {
        if (config.buttonEvents && phase != Phase.IDLE) oneShotEvent = event
        if (phase == Phase.RUNNING) inclinePercent = value.coerceIn(0, config.maxInclinePercent)
    }

    /** Ключ безпеки вийнято. Припущення: полотно зупиняється одразу, без гальмування 63. */
    public fun pullKey() {
        keyInserted = false
        oneShotEvent = KeypadEvent.QUICK_STOP.codes.first
        phase = Phase.IDLE
        speedTenthsKmh = 0
        inclinePercent = 0
        calories = 0.0
        summaryShown = true
    }

    public fun insertKey() {
        keyInserted = true
    }

    /** Пульс з ручок; 0 — руки прибрано. */
    public fun setHeartRate(bpm: Int) {
        require(bpm in 0..255)
        heartRateBpm = bpm
        if (bpm == 0) heartbeatOn = false
    }

    // ---- Внутрішнє ----

    private fun onCommand(command: CommandFrame) {
        when (command.command) {
            CommandCode.START -> when {
                phase == Phase.IDLE && keyInserted -> beginCountdown()
                // Луна: на кожен кадр START під час старту клавіатура повторює 01.
                phase == Phase.COUNTDOWN -> oneShotEvent = KeypadEvent.START.codes.first
                else -> Unit
            }
            CommandCode.STOP -> stopRequested()
            CommandCode.SET_SPEED -> if (phase == Phase.RUNNING) speedTenthsKmh = clampSpeed(command.speedTenthsKmh)
            CommandCode.SET_INCLINE -> if (phase == Phase.RUNNING) {
                inclinePercent = command.inclinePercent.coerceIn(0, config.maxInclinePercent)
            }
            else -> Unit // NONE і неперевірені команди клавіатура ігнорує
        }
    }

    private fun beginCountdown() {
        phase = Phase.COUNTDOWN
        countdownFrames = 0
        oneShotEvent = KeypadEvent.START.codes.first
        elapsedMs = 0
        distanceMeters = 0.0
        calories = 0.0
        summaryShown = false
        speedTenthsKmh = COUNTDOWN_DIGITS
    }

    private fun stopRequested() {
        when (phase) {
            Phase.RUNNING -> {
                phase = Phase.BRAKING
                resetSummaryAfterBraking = false
                // Дамп tx-start-stop: STOP на 0.3 км/год — одразу 02, без 63.
                brakeHoldFrames = if (speedTenthsKmh <= STOP_WITHOUT_BRAKING_MAX) 0 else BRAKE_HOLD_FRAMES
            }
            // Припущення: STOP під час відліку скасовує старт без гальмування.
            Phase.COUNTDOWN -> {
                phase = Phase.IDLE
                speedTenthsKmh = 0
                oneShotEvent = KeypadEvent.STOP.codes.first
            }
            Phase.IDLE -> {
                oneShotEvent = KeypadEvent.STOP.codes.first
                // Друге натискання «Стоп» скидає підсумок.
                if (summaryShown) {
                    summaryShown = false
                    elapsedMs = 0
                    distanceMeters = 0.0
                }
            }
            Phase.BRAKING -> resetSummaryAfterBraking = true
        }
    }

    private fun clampSpeed(value: Int): Int = value.coerceIn(config.startSpeedTenthsKmh, config.maxSpeedTenthsKmh)

    private fun stepFrame(): ByteArray {
        var event = oneShotEvent
        oneShotEvent = 0
        val dtMs = config.framePeriodMs
        when (phase) {
            Phase.IDLE -> Unit
            Phase.COUNTDOWN -> {
                countdownFrames++
                val digit = COUNTDOWN_DIGITS - countdownFrames / config.countdownFramesPerDigit
                if (digit >= 1) {
                    speedTenthsKmh = digit
                } else {
                    phase = Phase.RUNNING
                    speedTenthsKmh = config.startSpeedTenthsKmh
                }
            }
            Phase.RUNNING -> integrate(dtMs)
            Phase.BRAKING -> {
                integrate(dtMs)
                // Дамп tx-speed-cmd21 (STOP з 1.0): 63 на 1.0 ×4, далі −0.1/кадр до 0.4, потім 0 з 02.
                when {
                    brakeHoldFrames > 0 -> brakeHoldFrames--
                    speedTenthsKmh > BRAKE_JUMP_AT -> speedTenthsKmh--
                    else -> speedTenthsKmh = 0
                }
                if (speedTenthsKmh <= 0) {
                    speedTenthsKmh = 0
                    phase = Phase.IDLE
                    inclinePercent = 0
                    calories = 0.0
                    summaryShown = !resetSummaryAfterBraking
                    if (resetSummaryAfterBraking) {
                        elapsedMs = 0
                        distanceMeters = 0.0
                        resetSummaryAfterBraking = false
                    }
                    event = KeypadEvent.STOP.codes.first
                } else if (event == 0) {
                    event = KeypadEvent.BRAKING.codes.first
                }
            }
        }
        updateHeartbeat(dtMs)
        return buildFrame(event)
    }

    private fun integrate(dtMs: Long) {
        elapsedMs += dtMs
        val metersPerSecond = speedTenthsKmh / 36.0
        distanceMeters += metersPerSecond * dtMs / 1000.0
        // Грубо: ~0.2 ккал/с на 10 км/год, як у дампах.
        calories += speedTenthsKmh / 100.0 * 0.2 * dtMs / 1000.0
    }

    private fun updateHeartbeat(dtMs: Long) {
        if (heartRateBpm == 0) return
        heartbeatAccumulatorMs += dtMs
        val beatMs = 60_000L / heartRateBpm
        while (heartbeatAccumulatorMs >= beatMs) {
            heartbeatAccumulatorMs -= beatMs
            heartbeatOn = !heartbeatOn
        }
    }

    private fun buildFrame(event: Int): ByteArray {
        val f = ByteArray(Protocol.STATUS_FRAME_LENGTH)
        val showTotals = phase != Phase.COUNTDOWN
        val totalSeconds = if (showTotals) (elapsedMs / 1000).toInt() else 0
        val meters = if (showTotals && reportsDistance) distanceMeters.toInt().coerceAtMost(MAX_DISTANCE) else 0
        val kcal = calories.toInt().coerceAtMost(0xFFFF)
        f[0] = Protocol.HEADER.toByte()
        f[2] = (speedTenthsKmh shr 8).toByte()
        f[3] = speedTenthsKmh.toByte()
        f[4] = inclinePercent.toByte()
        f[5] = event.toByte()
        f[6] = (kcal shr 8).toByte()
        f[7] = kcal.toByte()
        f[8] = heartRateBpm.toByte()
        f[10] = (if (heartbeatOn) HEARTBEAT_ON else 0).toByte()
        f[11] = (totalSeconds / 60).coerceAtMost(0xFF).toByte()
        f[12] = (totalSeconds % 60).toByte()
        f[13] = (meters / 100).toByte()
        f[14] = (meters % 100).toByte()
        f[15] = Protocol.xor(f, 0, Protocol.STATUS_FRAME_LENGTH - 1).toByte()
        return f
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val COUNTDOWN_DIGITS = 3
        const val HEARTBEAT_ON = 0x07
        const val MAX_DISTANCE = 25_599
        const val BRAKE_HOLD_FRAMES = 4
        const val BRAKE_JUMP_AT = 4
        const val STOP_WITHOUT_BRAKING_MAX = 3
        const val EVENT_SPEED_UP = 6
        const val EVENT_SPEED_DOWN = 7
        const val EVENT_INCLINE_UP = 8
        const val EVENT_INCLINE_DOWN = 9
        const val EVENT_SPEED_PRESET = 10
        const val EVENT_INCLINE_PRESET = 17
    }
}
