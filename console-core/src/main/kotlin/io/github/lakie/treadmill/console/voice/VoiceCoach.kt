package io.github.lakie.treadmill.console.voice

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.HeartRateSignal
import io.github.lakie.treadmill.console.ProgramPause
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramStatus
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.SegmentLength
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.ghost.GhostEvent
import io.github.lakie.treadmill.console.ghost.GhostRace
import io.github.lakie.treadmill.console.route.RouteEvent
import kotlin.math.abs

/**
 * Виділяє голосові події з кадрів доріжки й стану рушія програм. Кожна подія — один раз
 * (ключ у [said]); фільтр за налаштуваннями — [VoiceSettings.allows] у того, хто озвучує.
 *
 * **Лише читає.** Голос нічого не надсилає доріжці й не впливає на рушій.
 *
 * Програма:
 * - за ≤ 10 с до межі сегмента за часом — [VoiceEvent.SegmentSoon] (ціль з `ProgramStatus.next`,
 *   той самий відлік, що й попередження «Відмовитися / Зменшити»); пізніше за 5 с не починається;
 * - вхід у сегмент — [VoiceEvent.SegmentStart] («Інтервал 3 з 6, енергійна ходьба»), заминка — [VoiceEvent.Cooldown];
 * - інтервальна програма (≥ 2 робочі сегменти) — 3-2-1 в кінці робочого й відновлювального сегмента;
 * - половина і «залишилось 10 / 5 / 1 хв» (якщо програма вдвічі довша за поріг);
 * - FINISHED — [VoiceEvent.Finished]; утримання, втрата пульсу, пауза через ліміт — події безпеки.
 *
 * Без програми (вільне тренування, запис іде): кожен кілометр і кожні N хвилин.
 * Ghost Runner: [onGhost] з різницею в метрах — сам вирішує, коли говорити.
 */
public class VoiceCoach(private val clock: () -> Long = System::currentTimeMillis) {
    private var program: Program? = null
    private var lastIndex = -1
    private var lastPhase = ProgramPhase.IDLE
    private var hrLost = false
    private var limitPaused = false
    private val said = HashSet<String>()

    private var freeActive = false
    private var freeKm = 0
    private var freeMinutes = 0

    private var ghostAt: Long? = null
    private var ghostGap = 0
    private var ghostAhead: Boolean? = null

    public fun onFrame(t: Telemetry, s: ProgramStatus, sessionActive: Boolean, settings: VoiceSettings): List<VoiceEvent> {
        val out = ArrayList<VoiceEvent>(2)
        program(s, out)
        free(t, s, sessionActive, settings, out)
        return out
    }

    private fun program(s: ProgramStatus, out: MutableList<VoiceEvent>) {
        val p = s.program
        if (p == null || s.phase == ProgramPhase.IDLE) {
            resetProgram()
            return
        }
        if (p !== program) {
            resetProgram()
            program = p
        }
        if (s.phase == ProgramPhase.FINISHED) {
            if (lastPhase != ProgramPhase.FINISHED) once("finished", out) { VoiceEvent.Finished }
            lastPhase = s.phase
            return
        }
        // Пауза через ліміт профілю — подія безпеки на кожен вхід у паузу.
        val limit = s.phase == ProgramPhase.PAUSED && s.pause == ProgramPause.LIMIT
        if (limit && !limitPaused) out += VoiceEvent.ProfileLimit
        limitPaused = limit
        lastPhase = s.phase
        if (s.phase != ProgramPhase.RUNNING) return

        val work = p.segments.withIndex().filter { it.value.kind == SegmentKind.WORK }.map { it.index }
        val intervals = work.size >= 2
        val seg = s.segment ?: return
        if (s.segmentIndex != lastIndex) {
            lastIndex = s.segmentIndex
            if (seg.kind == SegmentKind.COOLDOWN) {
                once("cooldown", out) { VoiceEvent.Cooldown(s.targetSpeedTenthsKmh, s.endedEarly) }
            } else {
                val n = work.indexOf(s.segmentIndex).takeIf { it >= 0 && intervals }?.plus(1)
                once("start:${s.segmentIndex}", out) {
                    VoiceEvent.SegmentStart(s.segmentIndex, seg.kind, n, if (n != null) work.size else null, seg.label, s.targetSpeedTenthsKmh, s.targetInclinePercent)
                }
            }
        }
        s.next?.let { n ->
            if (n.secondsLeft >= SOON_MIN_SECONDS) {
                val confirm = s.upcoming?.needsConfirm == true
                once("soon:${s.segmentIndex + 1}", out) { VoiceEvent.SegmentSoon(s.segmentIndex + 1, n.secondsLeft, n.speedTenthsKmh, n.inclinePercent, confirm) }
            }
        }
        if (intervals && (seg.kind == SegmentKind.WORK || seg.kind == SegmentKind.RECOVERY) && seg.length is SegmentLength.Time &&
            s.segmentIndex + 1 < p.segments.size
        ) {
            val left = s.segmentRemaining
            if (left in 1..3) once("cd:${s.segmentIndex}:$left", out) { VoiceEvent.Countdown(s.segmentIndex, left) }
        }
        val total = p.estimatedSeconds
        val elapsed = s.elapsedEstimateSeconds
        if (total >= HALFWAY_MIN_SECONDS && elapsed * 2 >= total && elapsed * 2 < total + PROGRESS_WINDOW_SECONDS * 2) {
            once("half", out) { VoiceEvent.Halfway }
        }
        val remaining = total - elapsed
        for (m in MINUTES_LEFT) {
            if (total >= m * 120 && remaining in (m * 60 - PROGRESS_WINDOW_SECONDS + 1)..(m * 60)) once("left:$m", out) { VoiceEvent.MinutesLeft(m) }
        }
        s.held?.let { once("held:${s.segmentIndex}", out) { VoiceEvent.HoldConfirm(s.segmentIndex) } }
        val lost = s.heartRate == HeartRateSignal.LOST
        if (lost && !hrLost) out += VoiceEvent.HeartRateLost
        hrLost = lost
    }

    private fun free(t: Telemetry, s: ProgramStatus, sessionActive: Boolean, settings: VoiceSettings, out: MutableList<VoiceEvent>) {
        val active = sessionActive && s.program == null && t.belt == Belt.MOVING
        if (!sessionActive) {
            freeActive = false
            return
        }
        if (!active) return
        val km = t.distanceMeters / 1000
        val minutes = t.elapsedSeconds / 60
        if (!freeActive) {
            freeActive = true
            freeKm = km
            freeMinutes = minutes
            return
        }
        if (km > freeKm) {
            freeKm = km
            out += VoiceEvent.Distance(km)
        }
        val every = settings.freeEveryMinutes
        if (minutes > freeMinutes) {
            freeMinutes = minutes
            if (every > 0 && minutes % every == 0) out += VoiceEvent.Elapsed(minutes)
        }
    }

    /**
     * API для Ghost Runner: різниця з «привидом» у метрах (> 0 — людина попереду).
     * Говорить одразу на першому виклику і при зміні лідера (з запасом [GHOST_HYSTERESIS_M] м);
     * інакше — коли округлена різниця змінилась і минуло [GHOST_REPEAT_MS]; не частіше
     * [GHOST_MIN_GAP_MS]. Повертає подію або null.
     */
    public fun onGhost(gapMeters: Int): VoiceEvent.Ghost? {
        val now = clock()
        val rounded = roundGap(gapMeters)
        val ahead = when {
            gapMeters > GHOST_HYSTERESIS_M -> true
            gapMeters < -GHOST_HYSTERESIS_M -> false
            else -> ghostAhead
        }
        val last = ghostAt
        val speak = when {
            last == null -> true
            now - last < GHOST_MIN_GAP_MS -> false
            ahead != ghostAhead -> true
            rounded != ghostGap && now - last >= GHOST_REPEAT_MS -> true
            else -> false
        }
        if (!speak) return null
        ghostAt = now
        ghostGap = rounded
        ghostAhead = ahead
        return VoiceEvent.Ghost(rounded)
    }

    /**
     * Події [GhostRace] (вже з гістерезисом лідера й позначками розриву): обгін і фініш привида —
     * завжди; позначка розриву — не частіше [GHOST_MIN_GAP_MS].
     */
    public fun onGhostEvent(e: GhostEvent): VoiceEvent.Ghost? {
        val now = clock()
        val (gap, kind) = when (e) {
            is GhostEvent.Overtook -> e.gapMeters to GhostKind.OVERTOOK
            is GhostEvent.GhostOvertook -> e.gapMeters to GhostKind.OVERTAKEN
            is GhostEvent.GhostFinished -> e.gapMeters to GhostKind.GHOST_FINISHED
            is GhostEvent.Gap -> e.gapMeters to GhostKind.GAP
        }
        val last = ghostAt
        if (kind == GhostKind.GAP && last != null && now - last < GHOST_MIN_GAP_MS) return null
        ghostAt = now
        ghostGap = roundGap(gap)
        ghostAhead = if (gap > 0) true else if (gap < 0) false else ghostAhead
        return VoiceEvent.Ghost(ghostGap, kind)
    }

    /** Події маршруту (вже один раз кожна, з `RouteEventDetector`): підйом попереду й кінець. */
    public fun onRouteEvent(e: RouteEvent): VoiceEvent = when (e) {
        is RouteEvent.ClimbAhead -> VoiceEvent.RouteClimb(e.inMeters, e.peakIncline, e.clippedTo)
        RouteEvent.Finished -> VoiceEvent.RouteFinished
    }

    /** Нове порівняння з привидом — знову з першої фрази. */
    public fun resetGhost() {
        ghostAt = null
        ghostAhead = null
        ghostGap = 0
    }

    private fun roundGap(m: Int): Int {
        val a = abs(m)
        val r = when {
            a < 5 -> 0
            a < 20 -> (a + 2) / 5 * 5
            else -> (a + 5) / 10 * 10
        }
        return if (m < 0) -r else r
    }

    private inline fun once(key: String, out: MutableList<VoiceEvent>, event: () -> VoiceEvent) {
        if (said.add(key)) out += event()
    }

    private fun resetProgram() {
        program = null
        lastIndex = -1
        lastPhase = ProgramPhase.IDLE
        hrLost = false
        limitPaused = false
        said.clear()
    }

    public companion object {
        /** Попередження, що з'явилось пізніше (після паузи), не починаємо — далі відлік чи старт сегмента. */
        public const val SOON_MIN_SECONDS: Int = 5
        public const val HALFWAY_MIN_SECONDS: Int = 10 * 60
        public val MINUTES_LEFT: List<Int> = listOf(10, 5, 1)

        /** Подія прогресу, що запізнилась більше ніж на 30 с (пауза, перехід), не звучить. */
        public const val PROGRESS_WINDOW_SECONDS: Int = 30
        public const val GHOST_HYSTERESIS_M: Int = 5
        public const val GHOST_MIN_GAP_MS: Long = 20_000
        public const val GHOST_REPEAT_MS: Long = 60_000
    }
}
