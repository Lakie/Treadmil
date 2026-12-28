package io.github.lakie.treadmill.console.ghost

/** Стан змагання з привидом для екрана, панелі й голосу. */
public data class GhostStatus(
    /** Ти мінус привид, м: > 0 — ти попереду. */
    val gapMeters: Int,
    val ownMeters: Int,
    val ghostMeters: Int,
    /** Привид закінчив своє тренування (стоїть на фініші). */
    val ghostFinished: Boolean,
    /** Довжина смужки прогресу, м: дистанція привида або більша з двох. */
    val scaleMeters: Int,
)

/** Подія для голосового тренера (Voice Coach, Копач-3) — лише опис, озвучення — його частина. */
public sealed class GhostEvent {
    /** Ти обігнав привида; [gapMeters] — розрив після обгону. */
    public data class Overtook(val gapMeters: Int) : GhostEvent()

    /** Привид обігнав тебе. */
    public data class GhostOvertook(val gapMeters: Int) : GhostEvent()

    /** Розрив досяг нової позначки ([gapMeters] > 0 — ти попереду). */
    public data class Gap(val gapMeters: Int) : GhostEvent()

    /** Привид закінчив своє тренування; [gapMeters] — розрив на цю мить. */
    public data class GhostFinished(val gapMeters: Int) : GhostEvent()
}

/** Слухач подій привида (`docs/dev/ghost-runner.md`, «API для голосу»). Виклик — у потоці телеметрії консолі. */
public fun interface GhostEventListener {
    public fun onGhostEvent(event: GhostEvent)
}

/**
 * Змагання з привидом. **Лише відображення:** не має доступу до доріжки й нічого не шле —
 * отримує час руху й дистанцію поточної сесії (власні лічильники) і рахує розрив.
 *
 * Час — секунди **активного руху** поточної сесії: на паузі (полотно стоїть, лічильник доріжки не
 * йде) привид теж стоїть. Коротший привид після фінішу стоїть на своїй дистанції.
 *
 * Події з гістерезисом: зміна лідера — коли розрив перейшов на інший бік щонайменше на
 * [LEAD_HYSTERESIS_M]; «розрив N м» — на кожній новій позначці [GAP_STEP_M] (у бік збільшення).
 */
public class GhostRace(
    public val track: GhostTrack,
    private val listener: GhostEventListener = GhostEventListener { },
) {
    private var leader = 0 // 1 — ти, -1 — привид, 0 — ще не визначено
    private var lastMark = 0
    private var finishedSent = false

    public var status: GhostStatus = GhostStatus(0, 0, 0, false, track.distanceMeters)
        private set

    /** Новий кадр сесії: [seconds] активного руху і пройдені [meters]. */
    public fun onProgress(seconds: Int, meters: Int): GhostStatus {
        val ghost = track.distanceAt(seconds.toDouble()).toInt()
        val gap = meters - ghost
        val finished = seconds >= track.durationSeconds
        status = GhostStatus(gap, meters, ghost, finished, maxOf(track.distanceMeters, meters, 1))
        events(gap, finished)
        return status
    }

    private fun events(gap: Int, finished: Boolean) {
        when {
            gap >= LEAD_HYSTERESIS_M && leader != 1 -> {
                if (leader == -1) listener.onGhostEvent(GhostEvent.Overtook(gap))
                leader = 1
                lastMark = 0
            }
            gap <= -LEAD_HYSTERESIS_M && leader != -1 -> {
                if (leader == 1) listener.onGhostEvent(GhostEvent.GhostOvertook(gap))
                leader = -1
                lastMark = 0
            }
        }
        val mark = (kotlin.math.abs(gap) / GAP_STEP_M) * GAP_STEP_M
        val sameSide = (gap > 0 && leader == 1) || (gap < 0 && leader == -1)
        if (sameSide && mark > lastMark) {
            lastMark = mark
            listener.onGhostEvent(GhostEvent.Gap(if (gap > 0) mark else -mark))
        }
        if (finished && !finishedSent) {
            finishedSent = true
            listener.onGhostEvent(GhostEvent.GhostFinished(gap))
        }
    }

    public companion object {
        public const val LEAD_HYSTERESIS_M: Int = 5
        public const val GAP_STEP_M: Int = 50
    }
}
