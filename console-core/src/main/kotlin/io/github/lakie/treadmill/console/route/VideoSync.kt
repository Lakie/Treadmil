package io.github.lakie.treadmill.console.route

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong

/** Налаштування синхронізації відео. */
public data class VideoSyncConfig(
    val minRate: Double = 0.5,
    val maxRate: Double = 2.0,
    /** Стала часу згладжування rate, мс. */
    val smoothingMs: Long = 2_500,
    /** Розходження позиції, після якого — seek (мс). Менше — м'яка зміна rate. */
    val seekThresholdMs: Long = 8_000,
    /** За скільки мс прагнемо «з'їсти» розходження зміною rate. */
    val correctionHorizonMs: Long = 10_000,
    /** Найбільша поправка rate від розходження: ±30 %. */
    val maxCorrection: Double = 0.3,
    /** Не міняти rate через дрібниці: крок ≥ 0,02. */
    val minRateStep: Double = 0.02,
    /** Після seek стільки не судимо про позицію (плеєр оновлює її з запізненням). */
    val seekSettleMs: Long = 2_500,
    /** Без rate: відео попереду більше за це — пауза, доки людина не наздожене. */
    val discreteAheadMs: Long = 1_500,
    /** Без rate: відео позаду більше за це — seek уперед. */
    val discreteSeekMs: Long = 4_000,
) {
    init {
        require(minRate > 0 && maxRate >= minRate && maxRate <= 4.0) { "межі rate $minRate..$maxRate" }
    }
}

/** Що зробити з плеєром: грати чи пауза, новий rate (null — не міняти), seek (null — ні). */
public data class VideoCommand(val play: Boolean, val rate: Double?, val seekToMs: Long?)

/** Як плеєр уміє змінювати швидкість. */
public enum class RateMode {
    /** `setPlaybackParams`/`setPlaybackRate` працює: м'яка зміна rate. */
    CONTINUOUS,

    /** Rate не підтримується: відео на 1×, пауза коли попереду, seek коли позаду. */
    DISCRETE,
}

/**
 * Позиція у відео — за **пройденою дистанцією**, а не за часом: цільова позиція — момент запису,
 * коли автор був на тій самій дистанції ([RouteTimeline]). Rate = фактична швидкість полотна /
 * швидкість запису на ділянці, у межах [VideoSyncConfig.minRate]..[VideoSyncConfig.maxRate], зі
 * згладжуванням. Дрейф: м'яка поправка rate (до ±30 %), seek — лише при великому розходженні.
 * Полотно стоїть — відео на паузі.
 *
 * Лише рахує: плеєр і доріжку не чіпає. Час — монотонний, мс.
 */
public class VideoSync(private val config: VideoSyncConfig = VideoSyncConfig()) {
    private var smoothed: Double? = null
    private var sent: Double? = null
    private var lastAt: Long? = null
    private var settleUntil = Long.MIN_VALUE
    private var discreteHolding = false

    /** Останній rate після згладжування (для показу). */
    public val currentRate: Double get() = sent ?: 1.0

    /**
     * @param targetMs де має бути відео за пройденою дистанцією
     * @param baseRate фактична швидкість / швидкість запису (до обмежень)
     * @param moving полотно їде і маршрут не закінчено
     * @param positionMs де відео зараз (за плеєром)
     */
    public fun update(nowMs: Long, targetMs: Long, baseRate: Double, moving: Boolean, positionMs: Long, mode: RateMode = RateMode.CONTINUOUS): VideoCommand {
        val dt = lastAt?.let { (nowMs - it).coerceAtLeast(0) } ?: 0L
        lastAt = nowMs
        if (!moving || baseRate <= 0.0 || baseRate.isNaN()) {
            smoothed = null // після паузи — одразу до потрібного rate, без «розгону» з минулого
            discreteHolding = false
            return VideoCommand(play = false, rate = null, seekToMs = null)
        }
        val error = targetMs - positionMs // > 0 — відео відстає
        val settled = nowMs >= settleUntil
        if (mode == RateMode.DISCRETE) return discrete(nowMs, targetMs, error, settled)

        if (settled && abs(error) > config.seekThresholdMs) {
            settleUntil = nowMs + config.seekSettleMs
            val r = applyRate(clamp(baseRate), dt, reset = true)
            return VideoCommand(play = true, rate = r, seekToMs = targetMs.coerceAtLeast(0))
        }
        val correction = if (settled) (error.toDouble() / config.correctionHorizonMs).coerceIn(-config.maxCorrection, config.maxCorrection) else 0.0
        val desired = clamp(baseRate * (1 + correction))
        return VideoCommand(play = true, rate = applyRate(desired, dt, reset = false), seekToMs = null)
    }

    private fun discrete(nowMs: Long, targetMs: Long, error: Long, settled: Boolean): VideoCommand {
        val firstRate = if (sent == null) 1.0.also { sent = it } else null
        if (settled && error > config.discreteSeekMs) {
            settleUntil = nowMs + config.seekSettleMs
            discreteHolding = false
            return VideoCommand(play = true, rate = firstRate, seekToMs = targetMs.coerceAtLeast(0))
        }
        if (error < -config.discreteAheadMs) discreteHolding = true
        if (discreteHolding && error >= 0) discreteHolding = false
        return VideoCommand(play = !discreteHolding, rate = firstRate, seekToMs = null)
    }

    private fun clamp(r: Double): Double = r.coerceIn(config.minRate, config.maxRate)

    /** Експоненційне згладжування; новий rate — лише якщо змінився щонайменше на крок. */
    private fun applyRate(desired: Double, dtMs: Long, reset: Boolean): Double? {
        val s = smoothed
        val next = if (s == null || reset) desired else s + (desired - s) * (1 - exp(-dtMs.toDouble() / config.smoothingMs))
        smoothed = next
        val rounded = (next * 100).roundToLong() / 100.0
        val last = sent
        if (last != null && abs(rounded - last) < config.minRateStep) return null
        sent = rounded
        return rounded
    }
}

/**
 * Відображення дистанція → позиція у відео. З часом у треку: секунда запису + зсув
 * [RouteSidecar.videoOffsetSec]. Без часу — пропорційно тривалості відео (автор ішов рівно).
 */
public class RouteTimeline(
    private val profile: RouteProfile,
    private val videoOffsetMs: Long = 0,
    /** Тривалість відео, мс; без неї маршрут без часу синхронізувати не можна. */
    public val videoDurationMs: Long? = null,
) {
    public val canSync: Boolean get() = profile.hasTime || (videoDurationMs ?: 0) > 0

    public fun videoMsAt(meters: Double): Long? {
        val d = meters.coerceIn(0.0, profile.totalMeters)
        val ms = profile.timeAt(d)?.let { (it * 1000).roundToLong() + videoOffsetMs }
            ?: videoDurationMs?.takeIf { it > 0 }?.let { (d / profile.totalMeters * it).roundToLong() }
            ?: return null
        val max = videoDurationMs?.takeIf { it > 0 }
        return if (max != null) ms.coerceIn(0, max) else ms.coerceAtLeast(0)
    }

    /** Швидкість запису тут, м/с; без часу — середня за тривалістю відео. */
    public fun recordedSpeedAt(meters: Double): Double? =
        profile.recordedSpeedAt(meters) ?: videoDurationMs?.takeIf { it > 0 }?.let { (profile.totalMeters / (it / 1000.0)).coerceIn(RouteProfile.MIN_RECORDED_MPS, RouteProfile.MAX_RECORDED_MPS) }

    /** Rate без обмежень: швидкість полотна / швидкість запису. */
    public fun baseRate(meters: Double, beltSpeedTenthsKmh: Int): Double {
        val rec = recordedSpeedAt(meters) ?: return 0.0
        return beltSpeedTenthsKmh / 36.0 / rec
    }
}

/**
 * YouTube без треку: rate = фактична швидкість / «швидкість автора» (людина ввела чи вибрала
 * типову: ходьба 5, біг 10 км/год). Позиції немає — лише rate і пауза. [allowed] — швидкості, які
 * плеєр приймає (`getAvailablePlaybackRates` IFrame API, типово 0,25…2 з кроком 0,25): rate
 * округлюється до найближчої з гістерезисом, щоб не «стрибати» між сусідніми.
 */
public class PaceSync(
    private val authorSpeedKmh: Double,
    private val config: VideoSyncConfig = VideoSyncConfig(),
    allowed: List<Double>? = null,
) {
    private val steps: List<Double>? = allowed?.filter { it > 0 && it.isFinite() }?.sorted()?.distinct()?.takeIf { it.isNotEmpty() }
    private var smoothed: Double? = null
    private var lastAt: Long? = null
    private var sent: Double? = null

    init {
        require(authorSpeedKmh in 1.0..40.0) { "швидкість автора $authorSpeedKmh" }
    }

    public val currentRate: Double get() = sent ?: 1.0

    public fun update(nowMs: Long, beltSpeedTenthsKmh: Int, moving: Boolean): VideoCommand {
        val dt = lastAt?.let { (nowMs - it).coerceAtLeast(0) } ?: 0L
        lastAt = nowMs
        if (!moving || beltSpeedTenthsKmh <= 0) {
            smoothed = null
            return VideoCommand(play = false, rate = null, seekToMs = null)
        }
        val desired = (beltSpeedTenthsKmh / 10.0 / authorSpeedKmh).coerceIn(config.minRate, config.maxRate)
        val s = smoothed
        val next = if (s == null) desired else s + (desired - s) * (1 - exp(-dt.toDouble() / config.smoothingMs))
        smoothed = next
        val out = quantize(next)
        val last = sent
        if (last != null && abs(out - last) < MIN_CHANGE) return VideoCommand(play = true, rate = null, seekToMs = null)
        sent = out
        return VideoCommand(play = true, rate = out, seekToMs = null)
    }

    private fun quantize(r: Double): Double {
        val s = steps ?: return (r * 100).roundToLong() / 100.0
        val nearest = s.minByOrNull { abs(it - r) }!!
        val cur = sent ?: return nearest
        if (nearest == cur) return cur
        // Гістерезис: перейти на сусідній крок лише за 30 % його ширини після середини.
        val gap = abs(nearest - cur)
        return if (abs(r - cur) >= gap * (0.5 + HYSTERESIS)) nearest else cur
    }

    public companion object {
        public const val WALK_KMH: Double = 5.0
        public const val RUN_KMH: Double = 10.0

        /** Типові швидкості IFrame API, якщо плеєр не сказав своїх. */
        public val YOUTUBE_RATES: List<Double> = listOf(0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0)
        private const val HYSTERESIS = 0.3
        private const val MIN_CHANGE = 0.009
    }
}

/**
 * Чи плеєр справді змінює швидкість: порівнює хід позиції з годинником, поки просимо rate ≠ 1.
 * `setPlaybackParams` на деяких апаратних декодерах (RK3368, OMX) мовчки ігнорується — тоді
 * синхронізація переходить у [RateMode.DISCRETE]. Вердикт — після [windowMs] рівного відтворення.
 */
public class RateProbe(private val windowMs: Long = 6_000) {
    private var startAt: Long? = null
    private var startPos = 0L
    private var startRate = 0.0

    /** null — ще невідомо; true — rate працює; false — плеєр грає на 1× попри запит. */
    public var supported: Boolean? = null
        private set

    /** Викликати на кожне оновлення позиції. Seek, пауза чи зміна rate починають вікно заново. */
    public fun onProgress(nowMs: Long, positionMs: Long, requestedRate: Double, playing: Boolean, seeked: Boolean) {
        if (supported != null) return
        val start = startAt
        if (!playing || seeked || start == null || abs(requestedRate - startRate) > 0.01 || abs(requestedRate - 1.0) < MIN_DIFF) {
            startAt = if (playing && !seeked && abs(requestedRate - 1.0) >= MIN_DIFF) nowMs else null
            startPos = positionMs
            startRate = requestedRate
            return
        }
        val dt = nowMs - start
        if (dt < windowMs) return
        val measured = (positionMs - startPos).toDouble() / dt
        supported = when {
            abs(measured - requestedRate) <= abs(requestedRate - 1.0) / 2 -> true
            abs(measured - 1.0) < 0.08 -> false
            else -> null
        }
        if (supported == null) startAt = null
    }

    private companion object {
        const val MIN_DIFF = 0.15
    }
}

/** Що плеєр каже про себе на цьому кроці. */
public data class VideoPlayerView(val ready: Boolean, val playing: Boolean, val positionMs: Long)

/**
 * Відео маршруту в одному місці (для UI): дистанція сесії → [RouteTimeline] → [VideoSync], з
 * перевіркою [RateProbe]. Якщо rate не працює (рушій відмовив або позиція йде на 1×) — один раз
 * повертає rate 1,0 і далі дискретно: пауза, коли відео попереду, seek, коли позаду.
 *
 * Відео йде, поки полотно їде й маршрут триває ([RoutePhase.RUNNING] або [RoutePhase.PAUSED]: пауза
 * маршруту — це пауза **нахилу**, дистанція й відео йдуть далі). Доріжки не чіпає.
 */
public class RouteVideoDriver(private val timeline: RouteTimeline, config: VideoSyncConfig = VideoSyncConfig()) {
    private val sync = VideoSync(config)
    private val probe = RateProbe()
    private var requested = 1.0
    private var seekedLast = false
    private var forceNormal = false

    public var mode: RateMode = RateMode.CONTINUOUS
        private set

    /** Швидкість відео для показу («відео ×1,2»). */
    public val rate: Double get() = if (mode == RateMode.DISCRETE) 1.0 else sync.currentRate

    /** Рушій відповів «не вмію» на setRate. */
    public fun rateRefused() {
        if (mode == RateMode.DISCRETE) return
        mode = RateMode.DISCRETE
        forceNormal = true
    }

    /** null — плеєр ще не готовий, нічого не робити. */
    public fun tick(nowMs: Long, status: RouteStatus, beltSpeedTenthsKmh: Int, beltMoving: Boolean, player: VideoPlayerView): VideoCommand? {
        if (!player.ready) return null
        val moving = beltMoving && (status.phase == RoutePhase.RUNNING || status.phase == RoutePhase.PAUSED)
        val target = timeline.videoMsAt(status.distanceMeters) ?: return VideoCommand(play = false, rate = null, seekToMs = null)
        probe.onProgress(nowMs, player.positionMs, requested, player.playing, seekedLast)
        if (probe.supported == false) rateRefused()
        var cmd = sync.update(nowMs, target, timeline.baseRate(status.distanceMeters, beltSpeedTenthsKmh), moving, player.positionMs, mode)
        if (forceNormal) {
            forceNormal = false
            cmd = cmd.copy(rate = 1.0)
        }
        if (mode == RateMode.CONTINUOUS) cmd.rate?.let { requested = it }
        seekedLast = cmd.seekToMs != null
        return cmd
    }
}
