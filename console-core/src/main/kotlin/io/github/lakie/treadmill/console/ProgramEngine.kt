package io.github.lakie.treadmill.console

/**
 * Команди рушія програм — через `ITreadmill` з роллю PROGRAM (окремий токен). Повертають код
 * `TreadmillApi.RESULT_*`.
 *
 * **Зупинки тут немає за типом** (інваріант Р1): у порту лише старт (тільки з дії людини —
 * [ProgramEngine.begin]), швидкість, нахил і [release]. Арбітр лінку до того ж відкидає
 * зупинку від джерела PROGRAM. `ProgramEngineTest` перевіряє, що порт і код рушія не мають
 * жодного шляху до зупинки.
 */
public interface ProgramPort {
    public fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int

    public fun setSpeed(speedTenthsKmh: Int): Int

    public fun setIncline(inclinePercent: Int): Int

    /** Відпустити керування (токен PROGRAM). Нічого не шле: полотно лишається як було. */
    public fun release()
}

public enum class ProgramPhase {
    /** Програми немає. */
    IDLE,

    /** START надіслано з дії людини, чекаємо відліку й руху. */
    STARTING,
    RUNNING,

    /** Чекаємо «Продовжити» від людини ([ProgramPause] — чому). Команд не шлемо. */
    PAUSED,

    /** Усі сегменти пройдено: керування відпущено, полотно їде зі швидкістю заминки до «Стоп». */
    FINISHED,
}

public enum class ProgramPause {
    /** Людина змінила швидкість чи нахил (клавіатура або екран) — Р3a. */
    MANUAL,

    /** Лінк перевідкрито: автоматичні джерела утримуються, доки людина не поверне керування. */
    HOLD,

    /** Сервіс доріжки перезапустився (новий процес теж починає з утримання). */
    SERVICE,
}

/** Що показати на вкладці «Програма» і в банері. */
public data class ProgramStatus(
    val phase: ProgramPhase,
    val program: Program?,
    val segmentIndex: Int,
    /** Пройдено в поточному сегменті: секунд або метрів (як [SegmentLength.amount]). */
    val segmentDone: Int,
    val pause: ProgramPause?,
    /** Ціль поточного сегмента після лімітів профілю. */
    val targetSpeedTenthsKmh: Int,
    val targetInclinePercent: Int,
    val message: String?,
) {
    val segment: ProgramSegment? get() = program?.segments?.getOrNull(segmentIndex)
    val segmentRemaining: Int get() = segment?.let { maxOf(0, it.length.amount - segmentDone) } ?: 0
    val active: Boolean get() = phase == ProgramPhase.STARTING || phase == ProgramPhase.RUNNING || phase == ProgramPhase.PAUSED

    /** Секунд програми пройдено (сегменти за дистанцією — за оцінкою), для позначки на графіку. */
    val elapsedEstimateSeconds: Int
        get() {
            val p = program ?: return 0
            if (phase == ProgramPhase.FINISHED) return p.estimatedSeconds
            val before = p.segments.take(segmentIndex).sumOf { it.estimatedSeconds }
            val s = segment ?: return before
            val part = s.estimatedSeconds.toLong() * segmentDone / s.length.amount
            return before + minOf(part.toInt(), s.estimatedSeconds)
        }

    public companion object {
        public val NONE: ProgramStatus = ProgramStatus(ProgramPhase.IDLE, null, 0, 0, null, 0, 0, null)
    }
}

/**
 * Рушій програм тренувань — автоматичне джерело PROGRAM в арбітрі (Р3a).
 *
 * - **Старт лише з дії людини:** [begin] викликається тільки з кнопки (у `:app` —
 *   `ConsoleRuntime.startProgram(HumanTap, …)`). Кадри стану самі програму не запускають.
 * - **Хід — за кадрами доріжки:** час і дистанція сегмента рахуються з приросту
 *   `elapsedSeconds`/`distanceMeters` у кадрах руху. На межі сегмента — SET_SPEED і SET_INCLINE
 *   (ціль обрізана лімітами профілю).
 * - **Ручне втручання** (клавіатура чи екран) ставить програму на паузу: рахунок сегмента
 *   зупиняється, команд немає. Так само — утримання після перевідкриття лінку чи рестарту сервісу.
 *   Повертає лише людина: «Продовжити» → [resume].
 * - **Ніколи не зупиняє полотно.** Після останнього сегмента (заминка) рушій відпускає керування й
 *   нічого не шле: полотно їде зі швидкістю заминки, на екрані «Програму завершено — натисніть
 *   Стоп». Зупинка полотна людиною чи клавіатурою завершує програму.
 *
 * Чистий Kotlin, без потоків: усі виклики — з одного (головного) потоку.
 */
public class ProgramEngine(
    private val port: ProgramPort,
    private val limits: () -> ProfileLimits,
    /** Монотонний годинник, мс. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var program: Program? = null
    private var phase = ProgramPhase.IDLE
    private var index = 0
    private var done = 0
    private var pause: ProgramPause? = null
    private var message: String? = null
    private var telemetry = Telemetry.UNKNOWN

    private var startedAt = 0L
    private var sawMotion = false
    private var lastElapsed: Int? = null
    private var lastDistance: Int? = null
    private var pendingApply = false
    private var pendingApplyAt = 0L
    private var resumedAt: Long? = null
    private var lastRunningAt: Long? = null

    /** Останній код сервісу на команду рушія. */
    public var lastResult: Int = RESULT_OK
        private set

    public val status: ProgramStatus
        get() {
            val p = program
            val seg = p?.segments?.getOrNull(index)
            val l = limits()
            return ProgramStatus(
                phase = phase,
                program = p,
                segmentIndex = index,
                segmentDone = done,
                pause = pause,
                targetSpeedTenthsKmh = seg?.let { ProgramTargets.speed(it, l) } ?: 0,
                targetInclinePercent = seg?.let { ProgramTargets.incline(it, l) } ?: 0,
                message = message,
            )
        }

    /**
     * Почати програму — **лише з дотику людини**. START з цілями першого сегмента; відлік і рух
     * далі показує доріжка. Полотно має стояти (і не менше [ConsoleController.START_AFTER_IDLE_MS]
     * після руху, BUG-20), зв'язок — бути.
     */
    public fun begin(p: Program): Int {
        // Кадри спокою однакові й можуть не надходити — завислий старт знімаємо тут.
        if (phase == ProgramPhase.STARTING && !sawMotion && clock() - startedAt > START_TIMEOUT_MS) end(null)
        if (status.active) return RESULT_BUSY
        val t = telemetry
        if (t.link != LinkStatus.CONNECTED) return RESULT_NO_LINK
        if (t.belt != Belt.IDLE) return RESULT_NOT_IDLE
        val last = lastRunningAt
        if (last != null && clock() - last < ConsoleController.START_AFTER_IDLE_MS) return RESULT_NOT_IDLE
        val first = p.segments.first()
        val l = limits()
        val code = port.start(ProgramTargets.speed(first, l), ProgramTargets.incline(first, l))
        lastResult = code
        if (code != RESULT_OK) {
            port.release()
            return code
        }
        program = p
        phase = ProgramPhase.STARTING
        index = 0
        done = 0
        pause = null
        message = null
        startedAt = clock()
        sawMotion = false
        lastElapsed = null
        lastDistance = null
        pendingApply = false
        resumedAt = null
        return RESULT_OK
    }

    /**
     * «Продовжити» від людини після паузи. Виклик — лише після того, як сервіс зняв паузу й
     * утримання (`ConsoleRuntime.resumeProgram`: спершу `ITreadmill.resume` з токена UI).
     * Повторно шле цілі поточного сегмента.
     */
    public fun resume(): Int {
        if (phase != ProgramPhase.PAUSED) return RESULT_OK
        phase = ProgramPhase.RUNNING
        pause = null
        message = null
        resumedAt = clock()
        if (telemetry.belt == Belt.MOVING) apply() else pendingApply = true
        return lastResult
    }

    /** Людина завершила програму кнопкою: керування відпущено, полотно їде далі як було. */
    public fun cancel() {
        if (!status.active && phase != ProgramPhase.FINISHED) return
        val wasFinished = phase == ProgramPhase.FINISHED
        end(if (wasFinished || telemetry.belt != Belt.MOVING) null else "Програму завершено — полотно їде далі, зупинка — «Стоп»")
    }

    /** Процес сервісу доріжки зник: що з лінком — невідомо; далі тільки після «Продовжити». */
    public fun onServiceLost() {
        if (phase == ProgramPhase.STARTING || phase == ProgramPhase.RUNNING) toPause(ProgramPause.SERVICE)
    }

    /** Кадр стану доріжки. Команди — лише на межі сегмента (і повтор невдалої). */
    public fun onTelemetry(t: Telemetry) {
        telemetry = t
        if (t.belt == Belt.MOVING || t.belt == Belt.COUNTDOWN || t.belt == Belt.BRAKING) lastRunningAt = clock()
        when (phase) {
            ProgramPhase.IDLE -> return
            ProgramPhase.STARTING -> {
                if (t.belt == Belt.COUNTDOWN || t.belt == Belt.MOVING) sawMotion = true
                when {
                    t.belt == Belt.MOVING && t.link == LinkStatus.CONNECTED -> phase = ProgramPhase.RUNNING
                    sawMotion && (t.belt == Belt.IDLE || t.belt == Belt.BRAKING) -> return end("Програму скасовано")
                    // Доріжка не рушила (немає ключа тощо) — пояснює StartFeedback, рушій тихо відпускає.
                    !sawMotion && clock() - startedAt > START_TIMEOUT_MS -> return end(null)
                    else -> return
                }
            }
            ProgramPhase.RUNNING, ProgramPhase.PAUSED, ProgramPhase.FINISHED -> {
                if (t.link == LinkStatus.CONNECTED && (t.belt == Belt.IDLE || t.belt == Belt.BRAKING)) {
                    return end(if (phase == ProgramPhase.FINISHED) null else "Програму зупинено")
                }
            }
        }
        if (phase == ProgramPhase.FINISHED) return
        if (t.link != LinkStatus.CONNECTED || t.belt != Belt.MOVING || !t.hasStatus) return

        val de = delta(t.elapsedSeconds, lastElapsed, MAX_DELTA_SECONDS)
        val dd = delta(t.distanceMeters, lastDistance, MAX_DELTA_METERS)
        lastElapsed = t.elapsedSeconds
        lastDistance = t.distanceMeters

        val source = t.automaticSource
        if (source != null && source != ScreenMachine.PROGRAM) {
            return end("Керування перейняв інший застосунок — програму завершено")
        }
        val grace = inResumeGrace(t) // і кадр без паузи завершує грацію
        if (phase == ProgramPhase.RUNNING && t.automaticPaused && !grace) {
            return toPause(if (source == null) ProgramPause.HOLD else ProgramPause.MANUAL)
        }
        if (phase != ProgramPhase.RUNNING) return

        advance(de, dd)
        if (phase == ProgramPhase.RUNNING && pendingApply && clock() - pendingApplyAt >= RETRY_MS) apply()
    }

    /** Кадр зі старою паузою одразу після «Продовжити» не ставить програму на паузу знову. */
    private fun inResumeGrace(t: Telemetry): Boolean {
        val at = resumedAt ?: return false
        if (!t.automaticPaused || clock() - at > RESUME_GRACE_MS) {
            resumedAt = null
            return false
        }
        return true
    }

    private fun advance(elapsedDelta: Int, distanceDelta: Int) {
        val p = program ?: return
        var e = elapsedDelta
        var d = distanceDelta
        var moved = false
        while (true) {
            val seg = p.segments[index]
            val time = seg.length is SegmentLength.Time
            val used = if (time) e else d
            val remaining = seg.length.amount - done
            if (used < remaining) {
                done += used
                break
            }
            // Сегмент пройдено; надлишок того ж виду переходить у наступний.
            if (time) e -= remaining else d -= remaining
            index++
            done = 0
            moved = true
            if (index >= p.segments.size) {
                index = p.segments.size - 1
                done = p.segments.last().length.amount
                return finish()
            }
            val next = p.segments[index].length is SegmentLength.Time
            if (next != time) {
                e = 0
                d = 0
            }
        }
        if (moved) apply()
    }

    private fun apply() {
        val p = program ?: return
        val seg = p.segments[index]
        val l = limits()
        val r1 = port.setSpeed(ProgramTargets.speed(seg, l))
        val r2 = port.setIncline(ProgramTargets.incline(seg, l))
        lastResult = if (r1 != RESULT_OK) r1 else r2
        pendingApply = false
        when {
            r1 == RESULT_PAUSED || r2 == RESULT_PAUSED ->
                toPause(if (telemetry.automaticSource == ScreenMachine.PROGRAM) ProgramPause.MANUAL else ProgramPause.HOLD)
            r1 == RESULT_BUSY || r2 == RESULT_BUSY -> end("Зараз керує інша програма — програму завершено")
            r1 == RESULT_NOT_ALLOWED || r2 == RESULT_NOT_ALLOWED -> end("Програмі не дозволено керувати")
            r1 != RESULT_OK || r2 != RESULT_OK -> {
                // Немає зв'язку, сервіс перепідключається, полотно саме зупиняється — повтор пізніше.
                pendingApply = true
                pendingApplyAt = clock()
            }
        }
    }

    private fun toPause(reason: ProgramPause) {
        phase = ProgramPhase.PAUSED
        pause = reason
        resumedAt = null
        message = when (reason) {
            ProgramPause.MANUAL -> "Програма на паузі після ручної зміни"
            ProgramPause.HOLD -> "Зв'язок з доріжкою перевідкрито — програма чекає «Продовжити»"
            ProgramPause.SERVICE -> "Сервіс доріжки перезапустився — програма чекає «Продовжити»"
        }
    }

    private fun finish() {
        phase = ProgramPhase.FINISHED
        pause = null
        pendingApply = false
        message = FINISHED_MESSAGE
        port.release()
    }

    private fun end(text: String?) {
        if (phase != ProgramPhase.IDLE && phase != ProgramPhase.FINISHED) port.release()
        phase = ProgramPhase.IDLE
        program = null
        index = 0
        done = 0
        pause = null
        pendingApply = false
        resumedAt = null
        message = text
    }

    private fun delta(value: Int, last: Int?, max: Int): Int {
        if (last == null) return 0
        val d = value - last
        // Лічильник скинувся чи стрибнув (новий лінк) — не рахуємо.
        return if (d in 0..max) d else 0
    }

    public companion object {
        public const val FINISHED_MESSAGE: String = "Програму завершено — натисніть Стоп"

        /** Скільки чекати відліку після START; далі рушій тихо відпускає керування. */
        public const val START_TIMEOUT_MS: Long = 10_000
        public const val RESUME_GRACE_MS: Long = 3_000
        private const val RETRY_MS = 1_000L

        /** Більший стрибок лічильника між кадрами — не рух, а скидання (новий лінк, переповнення). */
        private const val MAX_DELTA_SECONDS = 120
        private const val MAX_DELTA_METERS = 600

        /** `TreadmillApi.RESULT_*`. */
        public const val RESULT_OK: Int = 0
        public const val RESULT_NO_LINK: Int = 1
        public const val RESULT_NOT_IDLE: Int = 2
        public const val RESULT_BUSY: Int = 5
        public const val RESULT_PAUSED: Int = 6
        public const val RESULT_NOT_ALLOWED: Int = 7
    }
}
