package io.github.lakie.treadmill.console

/**
 * Що в центральному вікні A2 (ADR 0001, Р13, Р14.3). Чужі застосунки в центр не вбудовуються
 * (С2 не пройшов): `ExternalApp` відкриває їх на весь екран з тонкою панеллю, а в центрі лишається
 * графік. `CompanionStream` — стрім з компаньйона, лише за прапорцем `companion.enabled`.
 */
public sealed class CenterContent {
    public data object Graph : CenterContent()
    public data object Program : CenterContent()
    public data object Media : CenterContent()
    public data class ExternalApp(val tile: LauncherTile) : CenterContent()
    public data object CompanionStream : CenterContent()
}

/** Стан центрального вікна в режимі компаньйона (макети 19, 19b, «немає сигналу»). */
public enum class CompanionUi { DISABLED, NOT_CONNECTED, CONNECTING, NO_SIGNAL, STREAMING }

/** Стан лінку компаньйона (дзеркало `companion.core.LinkState`, null — сесії немає). */
public enum class CompanionLink { CONNECTING, CONNECTED, STALE, LOST }

public object CompanionLogic {
    public fun state(enabled: Boolean, hostConfigured: Boolean, link: CompanionLink?, hasVideo: Boolean): CompanionUi = when {
        !enabled -> CompanionUi.DISABLED
        !hostConfigured || link == null || link == CompanionLink.LOST -> CompanionUi.NOT_CONNECTED
        link == CompanionLink.CONNECTING -> CompanionUi.CONNECTING
        !hasVideo || link == CompanionLink.STALE -> CompanionUi.NO_SIGNAL
        else -> CompanionUi.STREAMING
    }
}

/**
 * Чи показувати вікно стріму компаньйона. Воно — окреме системне вікно поверх консолі, тож
 * будь-який шар стану доріжки (відлік, гальмування, підсумок, «Ключ вийнято», «Немає зв'язку»)
 * його **ховає**: шари завжди видно повністю, «Ключ вийнято» — поверх усього.
 */
public object StreamVisibility {
    public fun show(ui: CompanionUi, layerShown: Boolean, overlayDenied: Boolean, pageVisible: Boolean): Boolean =
        ui == CompanionUi.STREAMING && !layerShown && !overlayDenied && pageVisible

    /** Межі змінились — тоді лише й шлемо `show` (без зайвого IPC на кожен кадр). */
    public fun boundsChanged(old: IntArray?, new: IntArray): Boolean = old == null || !old.contentEquals(new)
}

/** Точки графіка швидкості й нахилу: не більше [maxPoints], значення 0..1 від [scaleTop]. */
public object GraphData {
    public data class Series(val speed: List<Float>, val incline: List<Float>)

    public fun build(samples: List<Sample>, maxPoints: Int = 300): Series {
        if (samples.isEmpty()) return Series(emptyList(), emptyList())
        val step = maxOf(1, (samples.size + maxPoints - 1) / maxPoints)
        val picked = samples.filterIndexed { i, _ -> i % step == 0 || i == samples.lastIndex }
        val speedTop = maxOf(MIN_SPEED_SCALE, picked.maxOf { it.speedTenthsKmh }).toFloat()
        val inclineTop = maxOf(MIN_INCLINE_SCALE, picked.maxOf { it.inclinePercent }).toFloat() * INCLINE_HEADROOM
        return Series(
            picked.map { it.speedTenthsKmh / speedTop },
            picked.map { it.inclinePercent / inclineTop },
        )
    }

    private const val MIN_SPEED_SCALE = 60
    private const val MIN_INCLINE_SCALE = 5

    /** Нахил займає нижні ~2/3 висоти, щоб не зливався з лінією швидкості. */
    private const val INCLINE_HEADROOM = 1.5f
}
