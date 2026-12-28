package io.github.lakie.treadmill.console.route

import kotlin.math.roundToInt

/** Події маршруту для голосу й екрана. Лише опис — нічого не шлють доріжці. */
public sealed class RouteEvent {
    /** «Попереду підйом [peakIncline] % через [inMeters] м» (відстань округлено до 50 м). */
    public data class ClimbAhead(val inMeters: Int, val peakIncline: Int, val clippedTo: Int?) : RouteEvent()

    /** Маршрут пройдено: полотно їде далі, пропонуємо заминку. */
    public object Finished : RouteEvent()

    public val uk: String
        get() = when (this) {
            is ClimbAhead -> "Попереду підйом $peakIncline % через $inMeters м" + (clippedTo?.let { " (ліміт профілю — $it %)" } ?: "")
            Finished -> "Маршрут пройдено. Полотно їде далі — заминка чи «Стоп»."
        }
}

/**
 * Виділяє події зі стану маршруту, кожну один раз: підйом — коли до нього ≤ [announceMeters] м і
 * він не нижчий за [minIncline] %; кінець — на переході у FINISHED. Для Voice Coach — через
 * адаптер у `:app` (docs/dev/virtual-routes.md, «Інтеграція»).
 */
public class RouteEventDetector(
    private val announceMeters: Double = 250.0,
    private val minIncline: Int = 4,
) {
    private var route: String? = null
    private var announcedClimbAt = Double.NEGATIVE_INFINITY
    private var finished = false

    public fun onStatus(s: RouteStatus, limitPercent: Int?): List<RouteEvent> {
        if (s.routeId != route) {
            route = s.routeId
            announcedClimbAt = Double.NEGATIVE_INFINITY
            finished = false
        }
        if (s.routeId == null) return emptyList()
        val out = ArrayList<RouteEvent>(1)
        if (s.phase == RoutePhase.FINISHED && !finished) {
            finished = true
            out += RouteEvent.Finished
        }
        val c = s.climbAhead
        if (c != null && c.peakIncline >= minIncline && c.inMeters <= announceMeters) {
            val at = s.distanceMeters + c.inMeters
            // Той самий підйом (його початок рухається на крок сітки) — не повторюємо.
            if (at - announcedClimbAt > c.lengthMeters.coerceAtLeast(MIN_GAP_M)) {
                announcedClimbAt = at
                val rounded = maxOf(50, (c.inMeters / 50).roundToInt() * 50)
                out += RouteEvent.ClimbAhead(rounded, c.peakIncline, limitPercent?.takeIf { it < c.peakIncline })
            }
        }
        return out
    }

    private companion object {
        const val MIN_GAP_M = 100.0
    }
}
