package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Commands
import io.github.lakie.treadmill.protocol.KeypadEvent
import io.github.lakie.treadmill.protocol.KeypadStatus
import io.github.lakie.treadmill.protocol.KeypadStatusParser
import io.github.lakie.treadmill.protocol.Protocol
import io.github.lakie.treadmill.protocol.TreadmillLimits

/**
 * Лінк з клавіатурою: приймає кадри стану, виводить зв'язок і рух, формує кадри команд
 * для передачі кожні [LinkConfig.txPeriodMs] мс (ADR 0001, Р1, Р3, Р3a).
 *
 * Детермінований і без потоків: байти подає [onBytes], кадр для передачі бере [nextTxFrame],
 * час передається явно. Потоки і порт — у [LinkRunner]. Методи синхронізовані: UI і сервіс
 * можуть викликати їх з інших потоків.
 *
 * **Інваріант безпеки (Р1):** кадр STOP формується лише в [stop], тобто за явною дією людини
 * (LOCAL_UI) або стороннього застосунку з дозволом «керування». Втрата зв'язку, тайм-аути,
 * переривання послідовності старту, зникнення джерела, [prepareForUpdate], [close] — нічого не
 * шлють, полотно лишається як було. Аварійна зупинка — лише апаратна (ключ, кнопка Стоп).
 *
 * Команди подієві: кожна займає [Protocol.COMMAND_REPEAT_FRAMES] кадри, у решті кадрів `CMD = 0`.
 * Порожні кадри повторюють поточні швидкість і нахил із кадрів клавіатури (так поводився штатний
 * застосунок і так перевірено на доріжці).
 */
public class TreadmillLink(
    private val config: LinkConfig = LinkConfig(),
    limits: TreadmillLimits = TreadmillLimits.DEFAULT,
    policy: ExternalPolicy = ExternalPolicy.DENY_ALL,
) {
    private val parser = KeypadStatusParser()
    private val motionTracker = MotionTracker()
    private val arbiter = Arbiter(policy)
    private val txQueue = ArrayDeque<CommandFrame>()

    private var limits: TreadmillLimits = limits
    private var lastStatus: KeypadStatus? = null
    private var lastFrameAtNanos: Long? = null
    private var idleSinceNanos: Long? = null
    private var keyRemovedSinceIdle = false
    private var closed = false
    private var lastStopSentAtNanos: Long? = null
    private var nowNanos = 0L

    // Очікування від наших команд — щоб відрізнити їх від натискань кнопок.
    private var expectedSpeed: Int? = null
    private var expectedIncline: Int? = null
    private var expectationDeadline = 0L
    private var startRequestedAtNanos: Long? = null

    private var sequence = StartSequenceState.NONE
    private var sequenceDeadline = 0L

    private val listeners = ArrayList<(LinkSnapshot) -> Unit>()

    // ---------------------------------------------------------------- RX / TX

    /** Байти з порту, прочитані в момент [timestampNanos]. */
    @Synchronized
    public fun onBytes(bytes: ByteArray, offset: Int, length: Int, timestampNanos: Long) {
        advanceTime(timestampNanos)
        parser.feed(bytes, offset, length, timestampNanos) { onStatus(it, timestampNanos) }
    }

    /**
     * Наступний кадр для передачі (викликати кожні [LinkConfig.txPeriodMs]).
     * `null` — лінк закрито, передавати нічого не можна.
     */
    @Synchronized
    public fun nextTxFrame(nowNanos: Long): ByteArray? {
        advanceTime(nowNanos)
        if (closed) return null
        val frame = txQueue.removeFirstOrNull() ?: idleFrame()
        if (frame.command == CommandCode.STOP) lastStopSentAtNanos = nowNanos
        return frame.encode()
    }

    /** Транспорт упав або закрився. STOP не шлеться; зв'язок стане LOST за таймаутом. */
    @Synchronized
    public fun onTransportError() {
        parser.reset()
    }

    // ---------------------------------------------------------------- Керування

    /** Старт за Р3a: START → відлік → SET_SPEED → SET_INCLINE. Переривання ніколи не шле STOP. */
    @Synchronized
    public fun start(source: ControlSource, targetSpeedTenthsKmh: Int, targetInclinePercent: Int = 0): CommandResult {
        precheck()?.let { return it }
        if (motion() != Motion.IDLE) return CommandResult.REJECTED_NOT_IDLE
        // Ключ вийнято в цьому спокої: сторонній застосунок не стартує (Р3a). Людина біля консолі — може.
        if (keyRemovedSinceIdle && source is ControlSource.External) return CommandResult.REJECTED_KEY_REMOVED
        if (sequence.isActive) return CommandResult.REJECTED_BUSY
        val decision = arbiter.authorize(source, Arbiter.Action.START)
        if (decision != CommandResult.ACCEPTED) return decision
        arbiter.onAccepted(source, Arbiter.Action.START)
        val speed = limits.clampSpeed(targetSpeedTenthsKmh)
        val incline = if (targetInclinePercent <= 0) 0 else limits.clampIncline(targetInclinePercent)
        enqueue(Commands.start(speed, limits))
        startRequestedAtNanos = nowNanos
        setSequence(StartSequenceState(StartPhase.STARTING, source, speed, incline), config.startAckTimeoutMs)
        notifyListeners()
        return CommandResult.ACCEPTED
    }

    /**
     * STOP — **єдиний** шлях, яким застосунок шле STOP. Лише за явною дією людини (LOCAL_UI)
     * або стороннього застосунку з дозволом «керування»; програмі тренування заборонено.
     * Надсилається навіть при нестабільному зв'язку: це дія людини, і зайвий STOP безпечний.
     */
    @Synchronized
    public fun stop(source: ControlSource): CommandResult {
        if (closed) return CommandResult.REJECTED_CLOSED
        val decision = arbiter.authorize(source, Arbiter.Action.STOP)
        if (decision != CommandResult.ACCEPTED) return decision
        arbiter.onAccepted(source, Arbiter.Action.STOP)
        abortSequence(AbortReason.STOP_REQUESTED)
        txQueue.clear()
        clearExpectations()
        enqueue(Commands.stop())
        lastStopSentAtNanos = nowNanos
        notifyListeners()
        return CommandResult.ACCEPTED
    }

    @Synchronized
    public fun setSpeed(source: ControlSource, speedTenthsKmh: Int): CommandResult {
        precheck()?.let { return it }
        if (motion() != Motion.MOVING) return CommandResult.REJECTED_NOT_MOVING
        val decision = arbiter.authorize(source, Arbiter.Action.CONTROL)
        if (decision != CommandResult.ACCEPTED) return decision
        arbiter.onAccepted(source, Arbiter.Action.CONTROL)
        if (source != sequence.source) abortSequence(AbortReason.SUPERSEDED)
        val speed = limits.clampSpeed(speedTenthsKmh)
        enqueue(Commands.setSpeed(speed, currentIncline(), limits))
        expect(speed = speed)
        notifyListeners()
        return CommandResult.ACCEPTED
    }

    @Synchronized
    public fun setIncline(source: ControlSource, inclinePercent: Int): CommandResult {
        precheck()?.let { return it }
        if (motion() != Motion.MOVING) return CommandResult.REJECTED_NOT_MOVING
        val decision = arbiter.authorize(source, Arbiter.Action.CONTROL)
        if (decision != CommandResult.ACCEPTED) return decision
        arbiter.onAccepted(source, Arbiter.Action.CONTROL)
        if (source != sequence.source) abortSequence(AbortReason.SUPERSEDED)
        val incline = limits.clampIncline(inclinePercent)
        enqueue(Commands.setIncline(currentSpeedForCommand(), incline, limits))
        expect(incline = incline)
        notifyListeners()
        return CommandResult.ACCEPTED
    }

    /** Повернути керування автоматичному джерелу після ручного втручання (явна дія). */
    @Synchronized
    public fun resume(source: ControlSource): Boolean = arbiter.resume(source).also { notifyListeners() }

    /** Джерело зникло (застосунок закрився, програма завершилась). Полотно лишається як було. */
    @Synchronized
    public fun release(source: ControlSource) {
        arbiter.release(source)
        if (sequence.source == source) abortSequence(AbortReason.SUPERSEDED)
        notifyListeners()
    }

    /** Ліміти профілю; обрізаються загальними [TreadmillLimits.DEFAULT]. */
    @Synchronized
    public fun setLimits(profileLimits: TreadmillLimits) {
        limits = TreadmillLimits.DEFAULT.narrowedBy(profileLimits)
    }

    /**
     * Підготовка до самопереустановки (Р7.6): черга очищається, передача припиняється назавжди
     * для цього екземпляра. **STOP не шлеться.** Після цього [nextTxFrame] повертає `null`.
     */
    @Synchronized
    public fun prepareForUpdate() {
        shutdown()
    }

    /** Закрити лінк. STOP не шлеться. */
    @Synchronized
    public fun close() {
        shutdown()
    }

    // ---------------------------------------------------------------- Стан

    @Synchronized
    public fun snapshot(nowNanos: Long): LinkSnapshot {
        advanceTime(nowNanos)
        return buildSnapshot()
    }

    @Synchronized
    public fun addListener(listener: (LinkSnapshot) -> Unit) {
        listeners += listener
    }

    // ---------------------------------------------------------------- Внутрішнє

    private fun shutdown() {
        if (closed) return
        abortSequence(AbortReason.CLOSED)
        txQueue.clear()
        clearExpectations()
        closed = true
        notifyListeners()
    }

    private fun precheck(): CommandResult? = when {
        closed -> CommandResult.REJECTED_CLOSED
        connection() != Connection.CONNECTED -> CommandResult.REJECTED_NO_LINK
        else -> null
    }

    private fun enqueue(frame: CommandFrame) {
        repeat(Protocol.COMMAND_REPEAT_FRAMES) { txQueue.addLast(frame) }
    }

    private fun idleFrame(): CommandFrame {
        val status = lastStatus ?: return Commands.idle()
        return CommandFrame(
            status.speedTenthsKmh.coerceIn(0, 0xFFFF),
            status.inclinePercent.coerceIn(0, 0xFF),
            CommandCode.NONE,
        )
    }

    private fun currentIncline(): Int = lastStatus?.inclinePercent ?: 0

    private fun currentSpeedForCommand(): Int = expectedSpeed ?: lastStatus?.speedTenthsKmh ?: limits.minSpeedTenthsKmh

    private fun connection(): Connection {
        val last = lastFrameAtNanos ?: return Connection.LOST
        val age = nowNanos - last
        return when {
            age <= config.staleAfterMs * NANOS_PER_MS -> Connection.CONNECTED
            age <= config.lostAfterMs * NANOS_PER_MS -> Connection.STALE
            else -> Connection.LOST
        }
    }

    private fun motion(): Motion = if (connection() == Connection.CONNECTED) motionTracker.motion else Motion.UNKNOWN

    private fun advanceTime(now: Long) {
        if (now > nowNanos) nowNanos = now
        val wasConnected = connection()
        if (wasConnected != Connection.CONNECTED) {
            if (sequence.isActive) abortSequence(AbortReason.LINK_LOST)
            if (wasConnected == Connection.LOST && motionTracker.motion != Motion.UNKNOWN) {
                motionTracker.onLinkLost()
                idleSinceNanos = null
                notifyListeners()
            }
        }
        if (sequence.isActive && nowNanos > sequenceDeadline) abortSequence(AbortReason.TIMEOUT)
        if ((expectedSpeed != null || expectedIncline != null) && nowNanos > expectationDeadline) clearExpectations()
    }

    private fun onStatus(status: KeypadStatus, at: Long) {
        val previous = lastStatus
        lastStatus = status
        lastFrameAtNanos = at
        val previousMotion = motionTracker.motion
        val motion = motionTracker.update(status)

        when (status.event) {
            KeypadEvent.QUICK_STOP -> {
                keyRemovedSinceIdle = true
                abortSequence(AbortReason.KEY_REMOVED)
                arbiter.onManual()
            }
            KeypadEvent.START -> if (!ourStartPending()) {
                abortSequence(AbortReason.KEYPAD)
                arbiter.onManual()
            }
            KeypadEvent.STOP, KeypadEvent.BRAKING -> if (!ourStopRecent()) {
                abortSequence(AbortReason.KEYPAD)
                arbiter.onManual()
            }
            else -> Unit
        }
        if (previous != null && previousMotion == Motion.MOVING && motion == Motion.MOVING) detectKeypadChange(previous, status)

        if (motion == Motion.IDLE) {
            if (idleSinceNanos == null) idleSinceNanos = at
        } else {
            idleSinceNanos = null
            // Полотно знову запустили (кнопкою або з консолі) — ключ на місці.
            if (motion == Motion.COUNTDOWN || motion == Motion.MOVING) keyRemovedSinceIdle = false
        }
        advanceSequence(status, motion)
        notifyListeners()
    }

    private fun detectKeypadChange(previous: KeypadStatus, status: KeypadStatus) {
        val speedChanged = status.speedTenthsKmh != previous.speedTenthsKmh
        val inclineChanged = status.inclinePercent != previous.inclinePercent
        val speedOurs = expectedSpeed == status.speedTenthsKmh
        val inclineOurs = expectedIncline == status.inclinePercent
        if (speedOurs) expectedSpeed = null
        if (inclineOurs) expectedIncline = null
        if ((speedChanged && !speedOurs) || (inclineChanged && !inclineOurs)) {
            abortSequence(AbortReason.KEYPAD)
            arbiter.onManual()
        }
    }

    private fun advanceSequence(status: KeypadStatus, motion: Motion) {
        if (!sequence.isActive) return
        when (sequence.phase) {
            StartPhase.STARTING -> when (motion) {
                Motion.COUNTDOWN -> setSequence(sequence.copy(phase = StartPhase.COUNTDOWN), config.countdownTimeoutMs)
                Motion.MOVING -> sendSequenceSpeed()
                else -> Unit
            }
            StartPhase.COUNTDOWN -> when (motion) {
                Motion.MOVING -> sendSequenceSpeed()
                Motion.IDLE -> abortSequence(AbortReason.KEYPAD)
                else -> Unit
            }
            StartPhase.SETTING_SPEED -> if (status.speedTenthsKmh == sequence.targetSpeedTenthsKmh) {
                if (sequence.targetInclinePercent != status.inclinePercent) {
                    enqueue(Commands.setIncline(sequence.targetSpeedTenthsKmh, sequence.targetInclinePercent, limits))
                    expect(incline = sequence.targetInclinePercent)
                    setSequence(sequence.copy(phase = StartPhase.SETTING_INCLINE), config.commandConfirmTimeoutMs)
                } else {
                    setSequence(sequence.copy(phase = StartPhase.DONE), 0)
                }
            }
            StartPhase.SETTING_INCLINE -> if (status.inclinePercent == sequence.targetInclinePercent) {
                setSequence(sequence.copy(phase = StartPhase.DONE), 0)
            }
            else -> Unit
        }
    }

    private fun sendSequenceSpeed() {
        startRequestedAtNanos = null
        enqueue(Commands.setSpeed(sequence.targetSpeedTenthsKmh, currentIncline(), limits))
        expect(speed = sequence.targetSpeedTenthsKmh)
        setSequence(sequence.copy(phase = StartPhase.SETTING_SPEED), config.commandConfirmTimeoutMs)
    }

    private fun setSequence(state: StartSequenceState, timeoutMs: Long) {
        sequence = state
        sequenceDeadline = nowNanos + timeoutMs * NANOS_PER_MS
    }

    /** Переривання послідовності: черга її команд відкидається; **STOP не шлеться**. */
    private fun abortSequence(reason: AbortReason) {
        if (!sequence.isActive) return
        sequence = sequence.copy(phase = StartPhase.ABORTED, abortReason = reason)
        startRequestedAtNanos = null
        txQueue.removeAll { it.command != CommandCode.STOP }
        notifyListeners()
    }

    private fun ourStartPending(): Boolean {
        val at = startRequestedAtNanos ?: return false
        return nowNanos - at <= config.startAckTimeoutMs * NANOS_PER_MS
    }

    private fun ourStopRecent(): Boolean {
        val at = lastStopSentAtNanos ?: return false
        return nowNanos - at <= config.stopAttributionMs * NANOS_PER_MS
    }

    private fun expect(speed: Int? = null, incline: Int? = null) {
        if (speed != null) expectedSpeed = speed
        if (incline != null) expectedIncline = incline
        expectationDeadline = nowNanos + config.commandConfirmTimeoutMs * NANOS_PER_MS
    }

    private fun clearExpectations() {
        expectedSpeed = null
        expectedIncline = null
    }

    private fun buildSnapshot(): LinkSnapshot {
        val connection = connection()
        val motion = motion()
        val status = lastStatus
        val idleLongEnough = idleSinceNanos?.let { nowNanos - it >= config.idleForUpdateMs * NANOS_PER_MS } ?: false
        val safe = !closed && connection == Connection.CONNECTED && motion == Motion.IDLE && idleLongEnough &&
            status != null && status.speedTenthsKmh == 0 && status.eventCode == 0 && !sequence.isActive
        return LinkSnapshot(
            connection = connection,
            motion = motion,
            status = status,
            automaticSource = arbiter.automatic,
            automaticPaused = arbiter.paused,
            startSequence = sequence,
            keyRemovedSinceIdle = keyRemovedSinceIdle,
            closed = closed,
            safeForUpdate = safe,
        )
    }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        val snapshot = buildSnapshot()
        listeners.forEach { it(snapshot) }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
