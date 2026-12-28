package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.ScreenMachine
import io.github.lakie.treadmill.console.Telemetry
import kotlin.math.abs

/**
 * Порт маршруту — **лише нахил** через `ITreadmill` з роллю PROGRAM (той самий окремий токен, що й
 * у рушія програм). Ні старту, ні швидкості, ні зупинки тут немає за типом: швидкістю керує людина,
 * а відео підлаштовується під неї. Арбітр лінку до того ж відкидає зупинку від PROGRAM.
 */
public interface RouteInclinePort {
    public fun setIncline(inclinePercent: Int): Int

    /** Відпустити токен PROGRAM. Нічого не шле: полотно й нахил лишаються як були. */
    public fun release()
}

public enum class RoutePhase {
    IDLE,

    /** Людина натиснула «Почати маршрут», полотно ще стоїть: чекаємо руху (старт — кнопкою «Старт»). */
    ARMED,
    RUNNING,

    /** Керування нахилом на паузі ([RoutePause] — чому). Дистанція й відео йдуть далі. */
    PAUSED,

    /** Заминка після «Заминка» (дотик): нахил плавно до 0, далі керування відпущено. */
    COOLDOWN,

    /** Маршрут пройдено: керування відпущено, полотно їде як було до «Стоп» людини. */
    FINISHED,
}

public enum class RoutePause {
    /** Людина змінила нахил (клавіатура чи екран). Зміна швидкості паузи не дає — нею керує людина. */
    MANUAL,
    HOLD,
    SERVICE,

    /** Ліміт профілю не дає задати нахил (`RESULT_PROFILE_LIMIT`). */
    LIMIT,
}

/** Що показати під час маршруту. */
public data class RouteStatus(
    val phase: RoutePhase,
    val routeId: String?,
    val title: String?,
    /** Пройдено маршрутом, м (за власним лічильником сесії). */
    val distanceMeters: Double,
    val totalMeters: Double,
    /** Ціль нахилу після 0..15 %, гістерезису й ліміту профілю. */
    val targetIncline: Int,
    /** Нахил маршруту тут без ліміту профілю (0..15). */
    val routeIncline: Int,
    /** Зараз ціль обрізана лімітом профілю. */
    val clippedNow: Boolean,
    val pause: RoutePause?,
    val message: String?,
    /** Маршрут керує нахилом (є висоти й людина не вимкнула). */
    val inclineControl: Boolean,
    val climbAhead: ClimbAhead?,
    /** Пройдено метрів, на яких нахил маршруту був вищий за ліміт профілю. */
    val clippedMeters: Double,
) {
    val active: Boolean get() = phase == RoutePhase.ARMED || phase == RoutePhase.RUNNING || phase == RoutePhase.PAUSED || phase == RoutePhase.COOLDOWN
    val remainingMeters: Double get() = (totalMeters - distanceMeters).coerceAtLeast(0.0)

    public companion object {
        public val NONE: RouteStatus = RouteStatus(RoutePhase.IDLE, null, null, 0.0, 0.0, 0, 0, false, null, null, false, null, 0.0)
    }
}

/** Плавність: ≤ [stepPercent] % за крок, крок не частіше [intervalMs]; гістерезис округлення [hysteresisPercent]. */
public data class RouteInclinePolicy(
    val stepPercent: Int = 1,
    val intervalMs: Long = 2_000,
    val hysteresisPercent: Double = 0.3,
    /** Нахил доріжки ≠ останньої прийнятої цілі довше за це — беремо фактичний за основу кроку. */
    val resyncMs: Long = 8_000,
    /** Скільки чекати руху після «Почати маршрут» на стоячому полотні. */
    val armTimeoutMs: Long = 5 * 60_000,
    /**
     * Після будь-якої зміни швидкості крок нахилу чекає стільки (Суддя: кадр SET_INCLINE несе
     * швидкість — другий запобіжник до цілі в лінку, щоб не застати проміжну швидкість).
     */
    val speedSettleMs: Long = 3_000,
) {
    init {
        require(stepPercent in 1..2) { "крок нахилу $stepPercent" }
        require(intervalMs >= 500) { "інтервал $intervalMs" }
    }
}

/**
 * Віртуальний маршрут: нахил доріжки слідує за рельєфом, швидкість — за людиною.
 *
 * Гарантії ті самі, що в рушія програм ([ProgramEngine]), але лише для нахилу:
 * - **старт лише з дотику:** [begin] кличе тільки кнопка «Почати маршрут» (`HumanTap` у `:app`).
 *   Сам [begin] нічого не шле; на стоячому полотні маршрут чекає руху ([RoutePhase.ARMED]) —
 *   полотно запускає людина звичайною кнопкою «Старт»;
 * - **плавно:** ≤ 1 % за крок раз на 2 с ([RouteInclinePolicy]), від фактичного нахилу доріжки;
 * - **ліміт профілю:** ціль не вища за ліміт; спуски дають 0 %, понад 15 % — 15;
 * - **ручна зміна нахилу** ставить керування нахилом на паузу; повертає лише «Продовжити» ([resume]).
 *   Зміна швидкості паузи не дає (арбітр рахує осі, якими керує джерело, — docs/dev/service.md);
 * - **жодних команд швидкості й жодного STOP:** порт [RouteInclinePort] їх не має;
 * - **кінець маршруту — без зупинки:** керування відпущено, полотно їде, UI пропонує заминку.
 *
 * Дистанція — з власного лічильника сесії (`SessionRecorder.distanceMeters`): приріст між кадрами
 * руху з межею фізично можливого (одиничний хибний кадр не перекидає маршрут у кінець).
 *
 * Чистий Kotlin, без потоків: усі виклики — з одного (головного) потоку.
 */
public class RouteEngine(
    private val port: RouteInclinePort,
    private val limits: () -> ProfileLimits,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val policy: RouteInclinePolicy = RouteInclinePolicy(),
) {
    private var profile: RouteProfile? = null
    private var routeId: String? = null
    private var title: String? = null
    private var inclineControl = false
    private var phase = RoutePhase.IDLE
    private var pause: RoutePause? = null
    private var message: String? = null
    private var telemetry = Telemetry.UNKNOWN

    private var distance = 0.0
    private var clippedMeters = 0.0
    private var lastSession: Int? = null
    private var lastSessionAt = 0L
    private var outage = false
    private var armedAt = 0L

    private var held: Int? = null
    private var sentIncline: Int? = null

    /**
     * Нахил, який ми вважаємо «своїм»: базовий при старті/«Продовжити» і кожен, що збігся з нашою
     * командою. Фактичний нахил не дорівнює ні йому, ні останній команді — його змінила людина
     * (навіть якщо маршрут ще нічого не слав і лінк не знає автоматичного джерела) → пауза.
     */
    private var ownIncline: Int? = null
    private var rebaseNext = true
    private var lastStepAt = Long.MIN_VALUE / 2
    private var retryAt: Long? = null
    private var mismatchSince: Long? = null
    private var resumedAt: Long? = null
    private var holdsToken = false
    private var lastSpeed: Int? = null
    private var speedChangedAt = Long.MIN_VALUE / 2

    /** Де зупинилось полотно на попередньому маршруті — для «Продовжити маршрут з …». */
    public var stoppedAt: Pair<String, Double>? = null
        private set

    public var lastResult: Int = ProgramEngine.RESULT_OK
        private set

    public val status: RouteStatus
        get() {
            val p = profile
            val l = limits().maxInclinePercent
            val routeIncline = p?.let { RouteProfile.clampIncline(it.gradeAt(distance), null) } ?: 0
            return RouteStatus(
                phase = phase,
                routeId = routeId,
                title = title,
                distanceMeters = distance,
                totalMeters = p?.totalMeters ?: 0.0,
                targetIncline = if (phase == RoutePhase.COOLDOWN) 0 else held?.let { h -> if (l == null) h else minOf(h, l) } ?: 0,
                routeIncline = routeIncline,
                clippedNow = inclineControl && l != null && routeIncline > l,
                pause = pause,
                message = message,
                inclineControl = inclineControl,
                climbAhead = if (p != null && inclineControl && (phase == RoutePhase.RUNNING || phase == RoutePhase.PAUSED)) p.climbAhead(distance) else null,
                clippedMeters = clippedMeters,
            )
        }

    /**
     * «Почати маршрут» — **лише з дотику людини**. Нічого не шле. Полотно їде — керування
     * починається з наступного кадру руху; стоїть — чекаємо, доки людина запустить його «Старт».
     * [startAtMeters] — продовжити з місця (після зупинки полотна).
     */
    public fun begin(id: String, name: String, route: RouteProfile, controlIncline: Boolean = route.hasElevation, startAtMeters: Double = 0.0): Int {
        if (status.active) return ProgramEngine.RESULT_BUSY
        val t = telemetry
        if (t.link != LinkStatus.CONNECTED) return ProgramEngine.RESULT_NO_LINK
        profile = route
        routeId = id
        title = name
        inclineControl = controlIncline && route.hasElevation
        distance = startAtMeters.coerceIn(0.0, route.totalMeters)
        clippedMeters = 0.0
        pause = null
        message = null
        lastSession = null
        outage = false
        held = null
        sentIncline = null
        ownIncline = null
        rebaseNext = true
        retryAt = null
        mismatchSince = null
        resumedAt = null
        lastSpeed = null
        stoppedAt = null
        armedAt = clock()
        phase = if (t.belt == Belt.MOVING) RoutePhase.RUNNING else RoutePhase.ARMED
        return ProgramEngine.RESULT_OK
    }

    /** «Продовжити» від людини — після того, як сервіс зняв паузу (`ITreadmill.resume` з токена UI). */
    public fun resume(): Int {
        if (phase != RoutePhase.PAUSED) return ProgramEngine.RESULT_OK
        phase = RoutePhase.RUNNING
        pause = null
        message = null
        resumedAt = clock()
        rebaseNext = true
        retryAt = null
        lastStepAt = Long.MIN_VALUE / 2
        return if (telemetry.belt == Belt.MOVING) step(force = true) else ProgramEngine.RESULT_NOT_MOVING
    }

    /**
     * «Заминка» від людини (кінець маршруту чи раніше): нахил плавно до 0 %, потім керування
     * відпущено. Швидкість — як і весь маршрут — за людиною.
     */
    public fun cooldown(): Int {
        val p = profile ?: return ProgramEngine.RESULT_OK
        if (phase != RoutePhase.RUNNING && phase != RoutePhase.PAUSED && phase != RoutePhase.FINISHED) return ProgramEngine.RESULT_OK
        if (!inclineControl || telemetry.belt != Belt.MOVING) {
            finish(p, "Маршрут завершено — нахил залишено, зупинка — «Стоп»")
            return ProgramEngine.RESULT_OK
        }
        phase = RoutePhase.COOLDOWN
        pause = null
        message = "Заминка: нахил плавно до 0 %, швидкість — кнопками"
        rebaseNext = true
        resumedAt = clock()
        lastStepAt = Long.MIN_VALUE / 2
        return step(force = true)
    }

    /** «Завершити маршрут» кнопкою: керування відпущено, полотно й нахил — як були. */
    public fun cancel() {
        if (phase == RoutePhase.IDLE) return
        end(if (telemetry.belt == Belt.MOVING && phase != RoutePhase.FINISHED) "Маршрут завершено — полотно їде далі, зупинка — «Стоп»" else null)
    }

    public fun onServiceLost() {
        if (phase == RoutePhase.RUNNING || phase == RoutePhase.COOLDOWN) toPause(RoutePause.SERVICE)
        outage = true
    }

    /**
     * Кадр стану доріжки. [sessionMeters] — дистанція поточної сесії з власного лічильника
     * (`SessionRecorder.distanceMeters`). Команди нахилу — не частіше кроку плавності.
     */
    public fun onTelemetry(t: Telemetry, sessionMeters: Int) {
        telemetry = t
        when (phase) {
            RoutePhase.IDLE -> return
            RoutePhase.ARMED -> {
                if (t.belt == Belt.MOVING && t.link == LinkStatus.CONNECTED) {
                    phase = RoutePhase.RUNNING
                    lastSession = null
                } else {
                    if (clock() - armedAt > policy.armTimeoutMs) end("Маршрут не почався: полотно не рушило")
                    return
                }
            }
            else -> {
                if (t.link == LinkStatus.CONNECTED && (t.belt == Belt.IDLE || t.belt == Belt.BRAKING)) {
                    val p = profile
                    val id = routeId
                    val unfinished = phase != RoutePhase.FINISHED && p != null && distance < p.totalMeters - 1
                    end(if (phase == RoutePhase.FINISHED) null else "Маршрут зупинено на ${formatKm(distance)}")
                    if (unfinished && id != null) stoppedAt = id to distance
                    return
                }
            }
        }
        if (t.link != LinkStatus.CONNECTED || t.belt != Belt.MOVING || !t.hasStatus) {
            outage = true
            return
        }
        val p = profile ?: return
        val now = clock()
        val dd = distanceDelta(sessionMeters, now)
        if (phase != RoutePhase.FINISHED && dd > 0) {
            val before = distance
            distance = (distance + dd).coerceAtMost(p.totalMeters)
            if (inclineControl) {
                val l = limits().maxInclinePercent
                if (l != null && RouteProfile.clampIncline(p.gradeAt((before + distance) / 2), null) > l) clippedMeters += distance - before
            }
        }
        if (phase == RoutePhase.FINISHED) return

        val source = t.automaticSource
        if (holdsToken && source != null && source != ScreenMachine.PROGRAM) {
            return end("Керування перейняв інший застосунок — маршрут лише показує відео")
        }
        val grace = inResumeGrace(t)
        if ((phase == RoutePhase.RUNNING || phase == RoutePhase.COOLDOWN) && t.automaticPaused && !grace && (holdsToken || source == null)) {
            if (phase == RoutePhase.COOLDOWN) return finish(p, "Заминку перервано ручною зміною — керування у вас")
            return toPause(if (source == null) RoutePause.HOLD else RoutePause.MANUAL)
        }
        if (phase == RoutePhase.RUNNING && distance >= p.totalMeters) {
            return finish(p, FINISHED_MESSAGE)
        }
        if (phase != RoutePhase.RUNNING && phase != RoutePhase.COOLDOWN) return
        if (!inclineControl) return
        if (manualIncline(t, grace)) {
            if (phase == RoutePhase.COOLDOWN) return finish(p, "Заминку перервано ручною зміною — керування у вас")
            return toPause(RoutePause.MANUAL)
        }
        step(force = false)
    }

    /**
     * Людина змінила нахил: фактичний не дорівнює ні нашому базовому, ні останній команді. Команда,
     * яку доріжка ще не виконала (або загубила), лишає фактичний на базовому — це не людина.
     */
    private fun manualIncline(t: Telemetry, grace: Boolean): Boolean {
        val own = ownIncline ?: return false
        if (rebaseNext || grace) return false
        val actual = t.inclinePercent
        if (actual == sentIncline) {
            ownIncline = actual
            return false
        }
        return actual != own
    }

    private fun distanceDelta(session: Int, now: Long): Double {
        val last = lastSession
        lastSession = session
        val lastAt = lastSessionAt
        lastSessionAt = now
        if (last == null) return 0.0
        val d = session - last
        if (d <= 0) return 0.0
        val max = if (outage) MAX_OUTAGE_METERS else minOf(MAX_OUTAGE_METERS, ((now - lastAt).coerceAtLeast(0) * MAX_MM_PER_MS / 1000 + 10).toInt())
        outage = false
        return minOf(d, max).toDouble()
    }

    private fun inResumeGrace(t: Telemetry): Boolean {
        val at = resumedAt ?: return false
        if (!t.automaticPaused || clock() - at > ProgramEngine.RESUME_GRACE_MS) {
            resumedAt = null
            return false
        }
        return true
    }

    /** Ціль маршруту тут: 0..15 з гістерезисом округлення, далі ліміт профілю. */
    private fun desired(p: RouteProfile): Int {
        if (phase == RoutePhase.COOLDOWN) return 0
        val g = p.gradeAt(distance).coerceIn(0.0, RouteProfile.MAX_INCLINE.toDouble())
        val h = held
        held = if (h == null || abs(g - h) >= 0.5 + policy.hysteresisPercent) RouteProfile.clampIncline(g, null) else h
        val l = limits().maxInclinePercent
        return if (l == null) held!! else minOf(held!!, l.coerceAtLeast(0))
    }

    /** Один крок плавного переходу до цілі (якщо час і є куди). */
    private fun step(force: Boolean): Int {
        val p = profile ?: return ProgramEngine.RESULT_OK
        val target = desired(p)
        val now = clock()
        val t = telemetry
        if (t.belt != Belt.MOVING || !t.hasStatus) return ProgramEngine.RESULT_NOT_MOVING
        // Нахил доріжки не той, що ми задали, довго — команду могли викинути (кнопка клавіатури
        // іншої осі скидає чергу), беремо фактичний за основу.
        val sent = sentIncline
        if (sent != null && t.inclinePercent != sent) {
            val since = mismatchSince ?: now.also { mismatchSince = it }
            if (now - since >= policy.resyncMs) rebaseNext = true
        } else {
            mismatchSince = null
        }
        if (rebaseNext) {
            sentIncline = t.inclinePercent
            ownIncline = t.inclinePercent
            rebaseNext = false
            mismatchSince = null
        }
        val from = sentIncline ?: t.inclinePercent
        // Швидкість щойно змінилась (людина знижує 12→6) — крок нахилу почекає speedSettleMs.
        if (lastSpeed != null && t.speedTenthsKmh != lastSpeed) speedChangedAt = now
        lastSpeed = t.speedTenthsKmh
        if (!force && now - speedChangedAt < policy.speedSettleMs) return ProgramEngine.RESULT_OK
        val retry = retryAt
        val due = force || now - lastStepAt >= policy.intervalMs || (retry != null && now >= retry)
        if (!due) return ProgramEngine.RESULT_OK
        if (from == target) {
            if (phase == RoutePhase.COOLDOWN) finish(p, "Заминку завершено: нахил 0 %, зупинка — «Стоп»")
            return ProgramEngine.RESULT_OK
        }
        val next = if (target > from) minOf(target, from + policy.stepPercent) else maxOf(target, from - policy.stepPercent)
        return send(next)
    }

    private fun send(incline: Int): Int {
        val r = port.setIncline(incline)
        lastResult = r
        lastStepAt = clock()
        retryAt = null
        when (r) {
            ProgramEngine.RESULT_OK -> {
                sentIncline = incline
                holdsToken = true
                mismatchSince = null
            }
            ProgramEngine.RESULT_PAUSED -> toPause(if (telemetry.automaticSource == ScreenMachine.PROGRAM) RoutePause.MANUAL else RoutePause.HOLD)
            ProgramEngine.RESULT_BUSY -> end("Зараз керує інша програма — маршрут лише показує відео")
            ProgramEngine.RESULT_NOT_ALLOWED -> end("Маршруту не дозволено керувати нахилом")
            ProgramEngine.RESULT_PROFILE_LIMIT -> toPause(RoutePause.LIMIT)
            // Немає зв'язку, сервіс перепідключається — повтор за секунду.
            else -> retryAt = clock() + RETRY_MS
        }
        return r
    }

    private fun toPause(reason: RoutePause) {
        phase = RoutePhase.PAUSED
        pause = reason
        resumedAt = null
        retryAt = null
        message = when (reason) {
            RoutePause.MANUAL -> "Нахил змінено вручну — маршрут не керує нахилом до «Продовжити»"
            RoutePause.HOLD -> "Зв'язок з доріжкою перевідкрито — нахил чекає «Продовжити»"
            RoutePause.SERVICE -> "Сервіс доріжки перезапустився — нахил чекає «Продовжити»"
            RoutePause.LIMIT -> "Ліміт профілю не дає задати нахил — маршрут на паузі"
        }
    }

    private fun finish(p: RouteProfile, text: String) {
        phase = RoutePhase.FINISHED
        pause = null
        retryAt = null
        distance = distance.coerceAtMost(p.totalMeters)
        message = text
        releaseToken()
    }

    private fun end(text: String?) {
        if (phase != RoutePhase.IDLE) releaseToken()
        phase = RoutePhase.IDLE
        pause = null
        message = text
        retryAt = null
        held = null
        sentIncline = null
        ownIncline = null
    }

    private fun releaseToken() {
        if (holdsToken || inclineControl) port.release()
        holdsToken = false
    }

    public companion object {
        public const val FINISHED_MESSAGE: String = "Маршрут пройдено! Полотно їде далі — заминка чи «Стоп»"
        private const val RETRY_MS = 1_000L
        private const val MAX_OUTAGE_METERS = 600
        private const val MAX_MM_PER_MS = 7L

        public fun formatKm(meters: Double): String {
            val tenths = (meters / 100).toLong()
            return "${tenths / 10},${tenths % 10} км"
        }
    }
}
