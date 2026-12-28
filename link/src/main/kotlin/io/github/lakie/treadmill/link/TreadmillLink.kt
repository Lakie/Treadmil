package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Commands
import io.github.lakie.treadmill.protocol.KeypadEvent
import io.github.lakie.treadmill.protocol.KeypadStatus
import io.github.lakie.treadmill.protocol.KeypadStatusParser
import io.github.lakie.treadmill.protocol.TreadmillLimits

/**
 * Лінк з клавіатурою: приймає кадри стану, виводить зв'язок і рух, формує кадри команд
 * для передачі кожні [LinkConfig.txPeriodMs] мс (ADR 0001, Р1, Р3, Р3a).
 *
 * Детермінований і без потоків: байти подає [onBytes], кадр для передачі бере [nextTxFrame],
 * час передається явно. Потоки і порт — у [LinkRunner]. Стан захищено внутрішнім замком; слухачі
 * викликаються **поза** замком, а їхні винятки не виходять за межі лінку.
 *
 * **Інваріант безпеки (Р1):** кадр STOP формується лише в [stop], тобто за явною дією людини
 * (LOCAL_UI) або стороннього застосунку з дозволом «керування». Втрата зв'язку, тайм-аути,
 * переривання послідовності старту, зникнення джерела, [prepareForUpdate], [close] — нічого не
 * шлють, полотно лишається як було. Аварійна зупинка — лише апаратна (ключ, кнопка Стоп).
 *
 * Черга команд (Р3a):
 * - швидкість і нахил коалесцуються — у черзі лише останнє значення кожного;
 * - кнопка клавіатури, ручна зміна з екрана (для автоматичних джерел), [release], STALE/LOST
 *   викидають команди руху з черги; STOP від людини лишається;
 * - без зв'язку (STALE/LOST) команди руху не передаються;
 * - у кадрі SET_SPEED нахил, а в SET_INCLINE швидкість — наша остання ціль цієї осі, поки кадр стану
 *   її не підтвердив; інакше (немає цілі, людина змінила кнопкою доріжки) — фактичне значення після
 *   фільтра хибних кадрів. Без обрізання лімітами: обрізається лише значення, яке змінюємо
 *   (Суддя: SET_INCLINE з проміжною швидкістю 10 під час зниження 12→6 міг лишити доріжку на 10);
 * - повтори кадрів — [LinkConfig.startRepeat], [LinkConfig.stopRepeat], [LinkConfig.setRepeat].
 * У кадрах без команди (`CMD = 0`) — поточні швидкість і нахил із кадрів клавіатури.
 */
public class TreadmillLink(
    private val config: LinkConfig = LinkConfig(),
    limits: TreadmillLimits = TreadmillLimits.DEFAULT,
    policy: ExternalPolicy = ExternalPolicy.DENY_ALL,
    /**
     * Стан арбітра від попереднього лінку (перевідкриття порту, рестарт сервісу). Утримання
     * автоматичних джерел знімається першим кадром спокою або явним [resumeAutomatic].
     */
    arbiterState: ArbiterState = ArbiterState.FRESH,
) {
    private val lock = Any()
    private val parser = KeypadStatusParser()
    private val motionTracker = MotionTracker()
    private val arbiter = Arbiter(policy, arbiterState)

    private var limits: TreadmillLimits = limits
    private var lastStatus: KeypadStatus? = null
    private var lastFrameAtNanos: Long? = null
    private var idleSinceNanos: Long? = null

    /** Спокій почався справжньою зупинкою (гальмування, подія стопу, перший кадр) — див. [idleSettled]. */
    private var idleTrusted = false
    private var keyRemovedSinceIdle = false
    private var closed = false
    private var nowNanos = 0L

    // ---- Черга: одна команда «в польоті» + коалесцовані очікувані.
    private class Pending(val value: Int, val source: ControlSource)

    private class Inflight(val code: CommandCode, val value: Int, val source: ControlSource?, var framesLeft: Int, var retriesLeft: Int, var sentAtNanos: Long) {
        /** Кадри зі спокоєм (IDLE, без подій) після останньої передачі — підстава для повтору START. */
        var calmFrames = 0

        /** Час останнього кадру (або передачі); розрив довший за [LinkConfig.echoMaxGapMs] — «немає інформації». */
        var lastRxAtNanos = sentAtNanos

        /** Після передачі був розрив у кадрах: повтор START заборонено (могла загубитися кнопка Стоп). */
        var blind = false

        fun markSent(now: Long) {
            sentAtNanos = now
            lastRxAtNanos = now
            calmFrames = 0
            blind = false
        }
    }

    private var stopRequested = false
    private var pendingStart: Pending? = null
    private var pendingSpeed: Pending? = null
    private var pendingIncline: Pending? = null
    private var inflight: Inflight? = null

    // ---- Луна і атрибуція.
    private var lastAnyEventAtNanos = Long.MIN_VALUE
    private var lastStopEchoAtNanos = Long.MIN_VALUE
    private var startRequestedAtNanos: Long? = null
    private var ourStopSinceNanos: Long? = null

    // Значення, які ми просили (щоб відрізнити наші зміни від кнопок): значення → дедлайн.
    private val ourSpeeds = HashMap<Int, Long>()
    private val ourInclines = HashMap<Int, Long>()

    // Підтвердження ручної зміни другим кадром (захист від одиночного хибного кадру).
    private var confirmedSpeed: Int? = null
    private var confirmedIncline: Int? = null

    // Наша остання надіслана ціль кожної осі, ще не підтверджена кадром стану: її несе кадр
    // команди іншої осі. Скидається підтвердженням, ручною зміною цієї осі, зупинкою або за TTL.
    private var speedTarget: Int? = null
    private var speedTargetUntil = 0L
    private var inclineTarget: Int? = null
    private var inclineTargetUntil = 0L
    private var suspectSpeed: Int? = null
    private var suspectIncline: Int? = null

    private var sequence = StartSequenceState.NONE

    // Дистанція сесії: з пульта або, якщо він її не дає, інтегруванням підтвердженої швидкості.
    private val distance = DistanceEstimator()
    private var sequenceDeadline = 0L

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(LinkSnapshot) -> Unit>()

    @Volatile
    private var dirty = false

    /** Скільки винятків кинули слухачі (для діагностики; лінк їх ковтає). */
    @Volatile
    public var listenerErrors: Int = 0
        private set

    // ---------------------------------------------------------------- RX / TX

    /** Байти з порту, прочитані в момент [timestampNanos]. */
    public fun onBytes(bytes: ByteArray, offset: Int, length: Int, timestampNanos: Long) {
        synchronized(lock) {
            advanceTime(timestampNanos)
            parser.feed(bytes, offset, length, timestampNanos) { onStatus(it, timestampNanos) }
        }
        dispatch()
    }

    /**
     * Наступний кадр для передачі (викликати кожні [LinkConfig.txPeriodMs]).
     * `null` — лінк закрито, передавати нічого не можна.
     */
    public fun nextTxFrame(nowNanos: Long): ByteArray? {
        val frame = synchronized(lock) {
            advanceTime(nowNanos)
            if (closed) null else chooseFrame().encode()
        }
        dispatch()
        return frame
    }

    /** Транспорт упав або закрився. STOP не шлеться; зв'язок стане LOST за таймаутом. */
    public fun onTransportError() {
        synchronized(lock) { parser.reset() }
    }

    // ---------------------------------------------------------------- Керування

    /** Старт за Р3a: START → відлік → SET_SPEED → SET_INCLINE. Переривання ніколи не шле STOP. */
    public fun start(source: ControlSource, targetSpeedTenthsKmh: Int, targetInclinePercent: Int = 0): CommandResult = command {
        precheck()?.let { return@command it }
        if (motion() != Motion.IDLE) return@command CommandResult.REJECTED_NOT_IDLE
        // Ключ вийнято в цьому спокої: сторонній застосунок не стартує (Р3a). Людина біля консолі — може.
        if (keyRemovedSinceIdle && source is ControlSource.External) return@command CommandResult.REJECTED_KEY_REMOVED
        if (sequence.isActive || pendingStart != null) return@command CommandResult.REJECTED_BUSY
        val decision = arbiter.authorize(source, Arbiter.Action.START)
        if (decision != CommandResult.ACCEPTED) return@command decision
        arbiter.onAccepted(source, Arbiter.Action.START)
        val speed = limits.clampSpeed(targetSpeedTenthsKmh)
        val incline = if (targetInclinePercent <= 0) 0 else limits.clampIncline(targetInclinePercent)
        pendingStart = Pending(speed, source)
        startRequestedAtNanos = nowNanos
        ourStopSinceNanos = null
        setSequence(StartSequenceState(StartPhase.STARTING, source, speed, incline), config.startAckTimeoutMs)
        CommandResult.ACCEPTED
    }

    /**
     * STOP — **єдиний** шлях, яким застосунок шле STOP. Лише за явною дією людини (LOCAL_UI)
     * або стороннього застосунку з дозволом «керування»; програмі тренування заборонено.
     * Надсилається навіть при нестабільному зв'язку: це дія людини.
     */
    public fun stop(source: ControlSource): CommandResult = command {
        if (closed) return@command CommandResult.REJECTED_CLOSED
        val decision = arbiter.authorize(source, Arbiter.Action.STOP)
        if (decision != CommandResult.ACCEPTED) return@command decision
        arbiter.onAccepted(source, Arbiter.Action.STOP)
        abortSequence(AbortReason.STOP_REQUESTED)
        dropMotion(null)
        stopRequested = true
        ourStopSinceNanos = nowNanos
        CommandResult.ACCEPTED
    }

    public fun setSpeed(source: ControlSource, speedTenthsKmh: Int): CommandResult = command {
        precheck()?.let { return@command it }
        if (motion() != Motion.MOVING) return@command CommandResult.REJECTED_NOT_MOVING
        val decision = arbiter.authorize(source, Arbiter.Action.CONTROL)
        if (decision != CommandResult.ACCEPTED) return@command decision
        val speed = limitedTarget(speedTenthsKmh, limits.clampSpeed(speedTenthsKmh), confirmedSpeed)
            ?: return@command CommandResult.REJECTED_PROFILE_LIMIT
        acceptControl(source, Axis.SPEED)
        pendingSpeed = Pending(speed, source)
        if (inflight?.code == CommandCode.SET_SPEED) inflight = null
        markOurs(ourSpeeds, speed)
        CommandResult.ACCEPTED
    }

    public fun setIncline(source: ControlSource, inclinePercent: Int): CommandResult = command {
        precheck()?.let { return@command it }
        if (motion() != Motion.MOVING) return@command CommandResult.REJECTED_NOT_MOVING
        val decision = arbiter.authorize(source, Arbiter.Action.CONTROL)
        if (decision != CommandResult.ACCEPTED) return@command decision
        val incline = limitedTarget(inclinePercent, limits.clampIncline(inclinePercent), confirmedIncline)
            ?: return@command CommandResult.REJECTED_PROFILE_LIMIT
        acceptControl(source, Axis.INCLINE)
        pendingIncline = Pending(incline, source)
        if (inflight?.code == CommandCode.SET_INCLINE) inflight = null
        markOurs(ourInclines, incline)
        CommandResult.ACCEPTED
    }

    /** Повернути керування автоматичному джерелу після ручного втручання (явна дія). */
    public fun resume(source: ControlSource): Boolean = command { arbiter.resume(source) }

    /** Людина повертає керування всім автоматичним джерелам (пауза і утримання після перевідкриття). */
    public fun resumeAutomatic() {
        command { arbiter.resumeAll() }
    }

    /** Стан арбітра — щоб передати новому лінку. */
    public fun arbiterState(): ArbiterState = synchronized(lock) { ArbiterState(arbiter.automatic, arbiter.paused, arbiter.hold, arbiter.axes) }

    /** Джерело зникло (застосунок закрився, програма завершилась). Його команди руху викидаються; полотно лишається як було. */
    public fun release(source: ControlSource) {
        command {
            arbiter.release(source)
            if (sequence.source == source) abortSequence(AbortReason.SUPERSEDED)
            dropMotion(source)
        }
    }

    /** Ліміти профілю; обрізаються загальними [TreadmillLimits.DEFAULT]. */
    public fun setLimits(profileLimits: TreadmillLimits) {
        synchronized(lock) { limits = TreadmillLimits.DEFAULT.narrowedBy(profileLimits) }
    }

    /**
     * Підготовка до самопереустановки (Р7.6): черга очищається, передача припиняється назавжди
     * для цього екземпляра. **STOP не шлеться.** Після цього [nextTxFrame] повертає `null`.
     */
    public fun prepareForUpdate() {
        command { shutdown() }
    }

    /** Закрити лінк. STOP не шлеться. */
    public fun close() {
        command { shutdown() }
    }

    // ---------------------------------------------------------------- Стан

    public fun snapshot(nowNanos: Long): LinkSnapshot {
        val s = synchronized(lock) {
            advanceTime(nowNanos)
            buildSnapshot()
        }
        dispatch()
        return s
    }

    public fun addListener(listener: (LinkSnapshot) -> Unit) {
        listeners += listener
    }

    // ---------------------------------------------------------------- Внутрішнє

    private inline fun <T> command(block: () -> T): T {
        val result = synchronized(lock) {
            dirty = true
            block()
        }
        dispatch()
        return result
    }

    /** Сповіщає слухачів поза замком; виняток слухача не зупиняє лінк і потік [LinkRunner]. */
    private fun dispatch() {
        if (!dirty || listeners.isEmpty()) {
            dirty = false
            return
        }
        val snapshot = synchronized(lock) {
            dirty = false
            buildSnapshot()
        }
        for (listener in listeners) {
            try {
                listener(snapshot)
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                listenerErrors++
            }
        }
    }

    private fun shutdown() {
        if (closed) return
        abortSequence(AbortReason.CLOSED)
        dropMotion(null)
        stopRequested = false
        inflight = null
        closed = true
    }

    /**
     * Що слати з урахуванням ліміту профілю ([clamped] — запит, обрізаний лімітом); `null` — нічого
     * не шлемо, `REJECTED_PROFILE_LIMIT`. R804: ліміт нахилу 0, фізичні 6 %, пресет «3» опускав
     * доріжку в 0 — дотик давав не те значення і не в той бік.
     * - [current] — лише **підтверджене** значення (після фільтра A, X, A), не останній кадр:
     *   одиночний хибний кадр «20,0» інакше пропустив би запит вище ліміту як «вниз» (BUG-29).
     *   Підтвердженого немає — запит вище ліміту відхиляється.
     * - Запит у межах ліміту — як є (зокрема підняте до мінімуму швидкості).
     * - Запит вище ліміту, нижчий за поточне фізичне ([current]), — **запитане значення**: людина
     *   сама знижує, і доріжка стає ближчою до ліміту; ні відмови, ні стрибка нижче запитаного
     *   (пресет «3» з 6 % при ліміті 0 → 3, «▼» з 6 при ліміті 3 → 5).
     * - Запит вище ліміту, не нижчий за поточне: ліміт вищий за поточне — ставимо ліміт; інакше
     *   нічого не шлемо: ліміт не знижує те, що людина виставила кнопками доріжки.
     */
    private fun limitedTarget(requested: Int, clamped: Int, current: Int?): Int? = when {
        clamped >= requested -> clamped
        current == null -> null
        requested < current -> requested
        clamped > current -> clamped
        else -> null
    }

    private fun precheck(): CommandResult? = when {
        closed -> CommandResult.REJECTED_CLOSED
        connection() != Connection.CONNECTED -> CommandResult.REJECTED_NO_LINK
        else -> null
    }

    private fun acceptControl(source: ControlSource, axis: Axis) {
        arbiter.onAccepted(source, Arbiter.Action.CONTROL, axis)
        if (source != sequence.source) abortSequence(AbortReason.SUPERSEDED)
        // Ручна зміна з екрана, що поставила автоматичне джерело на паузу: його команди з черги
        // більше не діють. Зміна іншої осі (швидкість під маршрутом, що керує нахилом) — не пауза.
        if (source == ControlSource.LocalUi && arbiter.paused) arbiter.automatic?.let { dropMotion(it) }
    }

    /** Викидає команди руху з черги: усі ([source] = null) або лише від [source]. STOP лишається. */
    private fun dropMotion(source: ControlSource?) {
        fun matches(s: ControlSource?) = source == null || s == source
        if (pendingStart?.source?.let(::matches) == true) pendingStart = null
        if (pendingSpeed?.source?.let(::matches) == true) pendingSpeed = null
        if (pendingIncline?.source?.let(::matches) == true) pendingIncline = null
        val f = inflight
        if (f != null && f.code != CommandCode.STOP && matches(f.source)) inflight = null
        if (source == null) startRequestedAtNanos = null
    }

    private fun hasPendingMotion(): Boolean =
        pendingStart != null || pendingSpeed != null || pendingIncline != null || (inflight?.code?.let { it != CommandCode.STOP } == true)

    // ---- Вибір кадру

    private fun chooseFrame(): CommandFrame {
        val connected = connection() == Connection.CONNECTED
        if (!connected) dropMotion(null)
        if (stopRequested && inflight?.code != CommandCode.STOP) {
            stopRequested = false
            inflight = Inflight(CommandCode.STOP, 0, null, config.stopRepeat.frames, config.stopRepeat.retriesIfNoEcho, nowNanos)
        }
        inflight?.let { f ->
            if (f.code != CommandCode.STOP && (!connected || suspectPending())) return idleFrame()
            if (f.framesLeft > 0) return send(f)
            val waited = nowNanos - f.sentAtNanos >= config.echoWaitMs * NANOS_PER_MS
            when (f.code) {
                CommandCode.STOP -> when {
                    lastStopEchoAtNanos >= f.sentAtNanos -> inflight = null
                    !waited -> return idleFrame() // чекаємо луну, нічого іншого не шлемо
                    f.retriesLeft > 0 -> return retry(f)
                    else -> {
                        // BUG-12: повтори вичерпано без луни — клавіатура STOP не почула. Атрибуцію
                        // знімаємо: наступний Стоп/гальмування — це вже людина біля доріжки.
                        inflight = null
                        ourStopSinceNanos = null
                    }
                }
                CommandCode.START -> {
                    if (nowNanos - f.lastRxAtNanos > config.echoMaxGapMs * NANOS_PER_MS) f.blind = true
                    val echoed = lastAnyEventAtNanos >= f.sentAtNanos || motionTracker.motion != Motion.IDLE
                    when {
                        // BUG-11: повтор START — лише якщо клавіатура безперервно показувала спокій
                        // (≥ 2 кадри IDLE без подій). Тиша — «немає інформації»: у ній могла загубитися
                        // кнопка Стоп, і другий START знову запустив би полотно.
                        echoed || f.blind || f.retriesLeft <= 0 -> inflight = null
                        waited && f.calmFrames >= MIN_CALM_FRAMES_FOR_RETRY -> return retry(f)
                        else -> return idleFrame()
                    }
                }
                else -> inflight = null
            }
        }
        if (!connected || suspectPending()) return idleFrame()
        pendingStart?.let {
            pendingStart = null
            return send(Inflight(CommandCode.START, it.value, it.source, config.startRepeat.frames, config.startRepeat.retriesIfNoEcho, nowNanos))
        }
        if (motionTracker.motion == Motion.MOVING) {
            pendingSpeed?.let {
                pendingSpeed = null
                return send(Inflight(CommandCode.SET_SPEED, it.value, it.source, config.setRepeat.frames, 0, nowNanos))
            }
            pendingIncline?.let {
                pendingIncline = null
                return send(Inflight(CommandCode.SET_INCLINE, it.value, it.source, config.setRepeat.frames, 0, nowNanos))
            }
        }
        return idleFrame()
    }

    private fun retry(f: Inflight): CommandFrame {
        f.retriesLeft--
        f.framesLeft = 1
        return send(f)
    }

    private fun send(f: Inflight): CommandFrame {
        f.framesLeft--
        f.markSent(nowNanos)
        inflight = f
        dirty = true
        return when (f.code) {
            CommandCode.STOP -> Commands.stop()
            CommandCode.START -> Commands.start(f.value, limits)
            CommandCode.SET_SPEED -> {
                markOurs(ourSpeeds, f.value)
                speedTarget = f.value
                speedTargetUntil = nowNanos + TARGET_TTL_MS * NANOS_PER_MS
                CommandFrame(f.value, carriedIncline(), CommandCode.SET_SPEED)
            }
            CommandCode.SET_INCLINE -> {
                markOurs(ourInclines, f.value)
                inclineTarget = f.value
                inclineTargetUntil = nowNanos + TARGET_TTL_MS * NANOS_PER_MS
                CommandFrame(carriedSpeed(), f.value, CommandCode.SET_INCLINE)
            }
            else -> idleFrame()
        }
    }

    /** Швидкість для кадру SET_INCLINE: наша непідтверджена ціль, інакше фактична після фільтра. */
    private fun carriedSpeed(): Int {
        val target = speedTarget?.takeIf { nowNanos < speedTargetUntil }
        return (target ?: confirmedSpeed ?: lastStatus?.speedTenthsKmh ?: 0).coerceIn(0, U16_MAX)
    }

    /** Нахил для кадру SET_SPEED — дзеркально до [carriedSpeed]. */
    private fun carriedIncline(): Int {
        val target = inclineTarget?.takeIf { nowNanos < inclineTargetUntil }
        return (target ?: confirmedIncline ?: lastStatus?.inclinePercent ?: 0).coerceIn(0, U8_MAX)
    }

    /** Кадр стану оброблено: ціль, яку він підтвердив, більше не потрібна; поза рухом — жодної. */
    private fun settleTargets(motion: Motion) {
        if (motion != Motion.MOVING) {
            speedTarget = null
            inclineTarget = null
            return
        }
        if (speedTarget != null && (confirmedSpeed == speedTarget || nowNanos >= speedTargetUntil)) speedTarget = null
        if (inclineTarget != null && (confirmedIncline == inclineTarget || nowNanos >= inclineTargetUntil)) inclineTarget = null
    }

    private fun idleFrame(): CommandFrame {
        val status = lastStatus ?: return Commands.idle()
        return CommandFrame(status.speedTenthsKmh.coerceIn(0, U16_MAX), status.inclinePercent.coerceIn(0, U8_MAX), CommandCode.NONE)
    }

    private fun suspectPending(): Boolean = suspectSpeed != null || suspectIncline != null

    // ---- Час і зв'язок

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
        val c = connection()
        if (c != Connection.CONNECTED) {
            if (sequence.isActive) abortSequence(AbortReason.LINK_LOST)
            if (hasPendingMotion()) {
                dropMotion(null)
                dirty = true
            }
            // Р7.4: «валідні кадри ≥ 3 с» — після будь-якої паузи спокій рахується заново.
            idleSinceNanos = null
            suspectSpeed = null
            suspectIncline = null
            if (c == Connection.LOST && motionTracker.motion != Motion.UNKNOWN) {
                motionTracker.onLinkLost()
                confirmedSpeed = null
                confirmedIncline = null
                dirty = true
            }
        }
        if (sequence.isActive && nowNanos > sequenceDeadline) abortSequence(AbortReason.TIMEOUT)
        ourSpeeds.values.removeAll { it < nowNanos }
        ourInclines.values.removeAll { it < nowNanos }
        ourStopSinceNanos?.let { if (nowNanos - it > config.stopAttributionMaxMs * NANOS_PER_MS) ourStopSinceNanos = null }
    }

    // ---- Кадри стану

    private fun onStatus(status: KeypadStatus, at: Long) {
        lastStatus = status
        lastFrameAtNanos = at
        dirty = true
        val previousMotion = motionTracker.motion
        val motion = motionTracker.update(status)
        val event = status.event

        if (status.eventCode != 0) lastAnyEventAtNanos = at
        inflight?.let { f ->
            if (f.code == CommandCode.START && at >= f.sentAtNanos) {
                if (at - f.lastRxAtNanos > config.echoMaxGapMs * NANOS_PER_MS) f.blind = true
                if (motion == Motion.IDLE && status.eventCode == 0) f.calmFrames++
                f.lastRxAtNanos = at
            }
        }
        // BUG-12: новий старт (наш чи кнопкою) — попередній STOP уже не наш.
        if (motion == Motion.COUNTDOWN || event == KeypadEvent.START) ourStopSinceNanos = null
        if (event == KeypadEvent.STOP || event == KeypadEvent.BRAKING || event == KeypadEvent.QUICK_STOP) lastStopEchoAtNanos = at

        when (event) {
            KeypadEvent.QUICK_STOP -> {
                keyRemovedSinceIdle = true
                abortSequence(AbortReason.KEY_REMOVED)
                onKeypadManual()
            }
            KeypadEvent.START -> if (!ourStartPending()) {
                abortSequence(AbortReason.KEYPAD)
                onKeypadManual()
            }
            KeypadEvent.STOP, KeypadEvent.BRAKING -> if (ourStopSinceNanos == null) {
                abortSequence(AbortReason.KEYPAD)
                onKeypadManual()
            }
            // Кнопки швидкості й нахилу клавіатури (коди Bodi 6–22) — ручне втручання.
            // Пауза — джерелу, що керує саме цією віссю.
            KeypadEvent.SPEED_UP, KeypadEvent.SPEED_DOWN, KeypadEvent.SPEED_PRESET -> {
                abortSequence(AbortReason.KEYPAD)
                onKeypadManual(setOf(Axis.SPEED))
            }
            KeypadEvent.INCLINE_UP, KeypadEvent.INCLINE_DOWN, KeypadEvent.INCLINE_PRESET -> {
                abortSequence(AbortReason.KEYPAD)
                onKeypadManual(setOf(Axis.INCLINE))
            }
            else -> Unit
        }
        // Атрибуція нашого STOP — до кінця гальмування (02) або спокою.
        if (ourStopSinceNanos != null && (event == KeypadEvent.STOP || (motion == Motion.IDLE && previousMotion != Motion.IDLE))) {
            ourStopSinceNanos = null
        }
        if (motion == Motion.MOVING && previousMotion == Motion.MOVING) {
            detectKeypadChange(status)
        } else {
            confirmedSpeed = status.speedTenthsKmh
            confirmedIncline = status.inclinePercent
            suspectSpeed = null
            suspectIncline = null
        }

        if (motion == Motion.IDLE) {
            if (idleSinceNanos == null) {
                idleSinceNanos = at
                // Справжня зупинка видна одразу: через гальмування (63), подію стопу (02), виймання
                // ключа (05) або з першого кадру лінку. Перехід MOVING → IDLE одним кадром без
                // гальмування — підозрілий: чекаємо idleSettleMs (BUG-16).
                idleTrusted = previousMotion == Motion.UNKNOWN || previousMotion == Motion.BRAKING ||
                    event == KeypadEvent.STOP || event == KeypadEvent.BRAKING || event == KeypadEvent.QUICK_STOP
            }
            // Утримання знімає лише стійкий спокій (≥ idleSettleMs), а не одиночний кадр зі
            // швидкістю 0 посеред бігу (BUG-16).
            if (idleSettled()) arbiter.onIdleSeen()
        } else {
            idleSinceNanos = null
            // Полотно знову запустили (кнопкою або з консолі) — ключ на місці.
            if (motion == Motion.COUNTDOWN || motion == Motion.MOVING) keyRemovedSinceIdle = false
        }
        settleTargets(motion)
        distance.onFrame(at, motion, confirmedSpeed ?: status.speedTenthsKmh, status.distanceMeters)
        advanceSequence(status, motion)
    }

    /**
     * Зміна швидкості чи нахилу, якої ми не просили, — кнопка клавіатури. Одиночний кадр з іншим
     * значенням лише «підозра»: поки вона є, команди руху не передаються; наступний кадр або
     * підтверджує ручну зміну, або повертається до попереднього значення (хибний кадр, ~1/3600 пошкоджень).
     */
    private fun detectKeypadChange(status: KeypadStatus) {
        val manualSpeed = classify(status.speedTenthsKmh, confirmedSpeed, suspectSpeed, ourSpeeds).also { (c, s, _) ->
            confirmedSpeed = c
            suspectSpeed = s
        }.third
        val manualIncline = classify(status.inclinePercent, confirmedIncline, suspectIncline, ourInclines).also { (c, s, _) ->
            confirmedIncline = c
            suspectIncline = s
        }.third
        if (manualSpeed || manualIncline) {
            abortSequence(AbortReason.KEYPAD)
            onKeypadManual(buildSet {
                if (manualSpeed) add(Axis.SPEED)
                if (manualIncline) add(Axis.INCLINE)
            })
        }
    }

    /**
     * → (підтверджене, підозра, ручна зміна). Підозру знімає лише повернення до попереднього
     * значення (A, X, A — хибний кадр). A, X, X — ручна зміна; A, X, Y — теж (кнопку могла
     * перекрити наша команда, але людина її натиснула).
     */
    private fun classify(value: Int, confirmed: Int?, suspect: Int?, ours: Map<Int, Long>): Triple<Int?, Int?, Boolean> = when {
        suspect != null && value == confirmed -> Triple(confirmed, null, false)
        suspect != null -> Triple(value, null, true)
        value == confirmed -> Triple(confirmed, null, false)
        ours.containsKey(value) -> Triple(value, null, false)
        else -> Triple(confirmed, value, false)
    }

    /**
     * Кнопка клавіатури: найвищий пріоритет — уся черга руху викидається (і команди іншої осі теж,
     * автоматичне джерело повторить їх само); автоматичне джерело, що керує цією віссю, — на паузі.
     */
    private fun onKeypadManual(changed: Set<Axis> = Axis.ALL) {
        // Людина змінила вісь кнопкою — наша ціль цієї осі вже не діє: далі фактичне значення.
        if (Axis.SPEED in changed) speedTarget = null
        if (Axis.INCLINE in changed) inclineTarget = null
        arbiter.onManual(changed)
        dropMotion(null)
    }

    private fun advanceSequence(status: KeypadStatus, motion: Motion) {
        if (!sequence.isActive) return
        when (sequence.phase) {
            StartPhase.STARTING -> when (motion) {
                Motion.COUNTDOWN -> setSequence(sequence.copy(phase = StartPhase.COUNTDOWN), config.countdownTimeoutMs)
                Motion.MOVING -> requestSequenceSpeed()
                else -> Unit
            }
            StartPhase.COUNTDOWN -> when (motion) {
                Motion.MOVING -> requestSequenceSpeed()
                Motion.IDLE -> abortSequence(AbortReason.KEYPAD)
                else -> Unit
            }
            StartPhase.SETTING_SPEED -> if (status.speedTenthsKmh == sequence.targetSpeedTenthsKmh) {
                if (sequence.targetInclinePercent != status.inclinePercent) {
                    pendingIncline = Pending(sequence.targetInclinePercent, requireNotNull(sequence.source))
                    markOurs(ourInclines, sequence.targetInclinePercent)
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

    private fun requestSequenceSpeed() {
        startRequestedAtNanos = null
        pendingSpeed = Pending(sequence.targetSpeedTenthsKmh, requireNotNull(sequence.source))
        markOurs(ourSpeeds, sequence.targetSpeedTenthsKmh)
        setSequence(sequence.copy(phase = StartPhase.SETTING_SPEED), config.commandConfirmTimeoutMs)
    }

    private fun setSequence(state: StartSequenceState, timeoutMs: Long) {
        sequence = state
        sequenceDeadline = nowNanos + timeoutMs * NANOS_PER_MS
        dirty = true
    }

    /** Переривання послідовності: її команди відкидаються; **STOP не шлеться**. */
    private fun abortSequence(reason: AbortReason) {
        if (!sequence.isActive) return
        val source = sequence.source
        sequence = sequence.copy(phase = StartPhase.ABORTED, abortReason = reason)
        startRequestedAtNanos = null
        if (source != null) dropMotion(source)
        dirty = true
    }

    private fun ourStartPending(): Boolean {
        val at = startRequestedAtNanos ?: return false
        return nowNanos - at <= config.startAckTimeoutMs * NANOS_PER_MS
    }

    private fun markOurs(map: HashMap<Int, Long>, value: Int) {
        map[value] = nowNanos + config.commandConfirmTimeoutMs * NANOS_PER_MS
    }

    private fun idleSettled(): Boolean =
        motion() == Motion.IDLE && idleSinceNanos?.let { idleTrusted || nowNanos - it >= config.idleSettleMs * NANOS_PER_MS } == true

    private fun buildSnapshot(): LinkSnapshot {
        val connection = connection()
        val motion = motion()
        val status = lastStatus
        val idleLongEnough = idleSinceNanos?.let { nowNanos - it >= config.idleForUpdateMs * NANOS_PER_MS } ?: false
        val safe = !closed && connection == Connection.CONNECTED && motion == Motion.IDLE && idleLongEnough &&
            status != null && status.speedTenthsKmh == 0 && status.eventCode == 0 && !sequence.isActive &&
            !hasPendingMotion() && !stopRequested
        return LinkSnapshot(
            connection = connection,
            motion = motion,
            status = status,
            automaticSource = arbiter.automatic,
            automaticPaused = arbiter.paused || arbiter.hold,
            startSequence = sequence,
            keyRemovedSinceIdle = keyRemovedSinceIdle,
            closed = closed,
            safeForUpdate = safe,
            automaticHold = arbiter.hold,
            idleSettled = idleSettled(),
            distanceMeters = distance.meters,
            distanceEstimated = distance.estimated,
        )
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        /** Скільки наша непідтверджена ціль осі може йти в кадрах іншої осі (далі — фактичне значення). */
        const val TARGET_TTL_MS = 10_000L
        const val U8_MAX = 0xFF
        const val U16_MAX = 0xFFFF
        const val MIN_CALM_FRAMES_FOR_RETRY = 2
    }
}
