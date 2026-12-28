package io.github.lakie.treadmill.console.ghost

import io.github.lakie.treadmill.console.Format

/** Тексти привида для екрана, тонкої панелі, підсумку й історії. */
public object GhostText {
    /** «Привид: +35 м попереду» / «Привид: −12 м позаду» / «Привид: поруч». */
    public fun line(s: GhostStatus): String = "Привид: " + when {
        s.gapMeters > 0 -> "+${s.gapMeters} м попереду"
        s.gapMeters < 0 -> "−${-s.gapMeters} м позаду"
        else -> "поруч"
    } + if (s.ghostFinished) " · привид фінішував" else ""

    /** Мінімум для тонкої панелі: «+35 м» / «−12 м». */
    public fun short(s: GhostStatus): String = when {
        s.gapMeters > 0 -> "+${s.gapMeters} м"
        s.gapMeters < 0 -> "−${-s.gapMeters} м"
        else -> "0 м"
    }

    /** Попереду — зелений, позаду — інший колір; розрив у межах гістерезису — нейтральний. */
    public fun ahead(s: GhostStatus): Boolean = s.gapMeters > 0

    /**
     * «Ти випередив себе на 1:12 / 210 м» або «Привид швидший на 0:40 / 95 м», коли час на спільній
     * дистанції і дистанція за спільний час кажуть одне. Інакше (BUG-37: повільніше, але довше) —
     * дві частини, кожна зі своїм знаком: «Спільна дистанція: привид швидший на 1:00 · за той самий
     * час ти пройшов на 2000 м більше».
     */
    public fun summary(c: GhostComparison): String {
        val t = Format.duration(kotlin.math.abs(c.deltaSeconds))
        val m = kotlin.math.abs(c.deltaMeters)
        if (c.deltaSeconds.toLong() * c.deltaMeters < 0) {
            val time = if (c.deltaSeconds > 0) "ти швидший на $t" else "привид швидший на $t"
            val dist = if (c.deltaMeters > 0) "ти пройшов на $m м більше" else "привид пройшов на $m м більше"
            return "Спільна дистанція: $time · за той самий час $dist"
        }
        return when {
            c.deltaSeconds > 0 || (c.deltaSeconds == 0 && c.deltaMeters > 0) -> "Ти випередив себе на $t / $m м"
            c.deltaSeconds < 0 || c.deltaMeters < 0 -> "Привид швидший на $t / $m м"
            else -> "Нічия з привидом"
        }
    }

    /** Розбивка по км: «1 км: 5:33 проти 6:40 (−1:07)». */
    public fun splits(c: GhostComparison): List<String> = c.splits.map { k ->
        val d = k.ownSeconds - k.ghostSeconds
        val sign = if (d < 0) "−" else if (d > 0) "+" else "±"
        "${k.km} км: ${Format.duration(k.ownSeconds)} проти ${Format.duration(k.ghostSeconds)} ($sign${Format.duration(kotlin.math.abs(d))})"
    }

    /** Позначка в історії: «з привидом (тренування від 12.12.2026)» і результат. */
    public fun historyMark(m: WorkoutGhostMeta, date: (Long) -> String): String? {
        val at = m.ghostStartedAtMillis ?: return null
        val base = "з привидом (тренування від ${date(at)})"
        val ds = m.deltaSeconds ?: return base
        val dm = m.deltaMeters ?: 0
        return "$base · " + summary(GhostComparison(ds, dm, 0, emptyList())).replaceFirstChar { it.lowercase() }
    }
}
