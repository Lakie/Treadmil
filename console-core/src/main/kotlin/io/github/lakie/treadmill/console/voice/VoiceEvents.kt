package io.github.lakie.treadmill.console.voice

import io.github.lakie.treadmill.console.SegmentKind

/**
 * Групи голосових підказок — те, що людина вмикає й вимикає в налаштуваннях профілю.
 * За замовчуванням увімкнено лише зміни сегментів і завершення.
 */
public enum class VoiceCategory(public val code: String, public val uk: String, public val defaultOn: Boolean) {
    SEGMENTS("segments", "Зміни сегментів: попередження за 10 с і початок; підйом на маршруті", true),
    COUNTDOWN("countdown", "Останні 3-2-1 секунди інтервалу", false),
    PROGRESS("progress", "Половина тренування, залишилось хвилин", false),
    FINISH("finish", "Заминка, завершення тренування й маршруту", true),
    HOLDS("holds", "Утримання: ліміт профілю, втрата пульсу, чекає «Підвищити»", false),
    GHOST("ghost", "Ghost Runner: попереду чи відстаєте", false),
    FREE_RUN("free", "Вільне тренування: кожен кілометр і кожні N хвилин", false),
    ;

    public companion object {
        public val DEFAULTS: Set<VoiceCategory> = entries.filter { it.defaultOn }.toSet()
        public fun parse(code: String): VoiceCategory? = entries.firstOrNull { it.code == code }
    }
}

/** Пріоритет у черзі фраз: безпека й ліміт > зміна сегмента > інформація. */
public enum class VoicePriority { INFO, SEGMENT, SAFETY }

/** Тоновий сигнал замість фрази (немає TTS потрібної мови або вибрано «лише сигнали»). */
public enum class VoiceTone { SHORT, DOUBLE, LONG, ALERT }

/**
 * Подія для голосу. Лише опис того, що сталося; голос **нічого не надсилає доріжці**.
 * [key] — для дедуплікації в черзі: фраза з тим самим ключем замінює попередню.
 * [ttlMs] — скільки фраза актуальна: застаріла відкидається, не озвучується.
 */
public sealed class VoiceEvent(
    public val category: VoiceCategory,
    public val priority: VoicePriority,
    public val ttlMs: Long,
) {
    public abstract val key: String

    /** Попередження перед зміною сегмента (за [secondsLeft] с): нова ціль. */
    public data class SegmentSoon(
        val segmentIndex: Int,
        val secondsLeft: Int,
        val speedTenthsKmh: Int,
        val inclinePercent: Int,
        /** Підвищення лише після «Підвищити» (L0, немає пульсу). */
        val needsConfirm: Boolean,
    ) : VoiceEvent(VoiceCategory.SEGMENTS, VoicePriority.SEGMENT, 4_000) {
        override val key: String get() = "soon:$segmentIndex"
    }

    /** Початок сегмента. [number]/[total] — номер інтервалу серед робочих (null — не інтервальна програма). */
    public data class SegmentStart(
        val segmentIndex: Int,
        val kind: SegmentKind,
        val number: Int?,
        val total: Int?,
        val label: String?,
        val speedTenthsKmh: Int,
        val inclinePercent: Int,
    ) : VoiceEvent(VoiceCategory.SEGMENTS, VoicePriority.SEGMENT, 6_000) {
        override val key: String get() = "start:$segmentIndex"
    }

    /** Останні секунди інтервалу: 3, 2, 1. */
    public data class Countdown(val segmentIndex: Int, val n: Int) : VoiceEvent(VoiceCategory.COUNTDOWN, VoicePriority.SEGMENT, 900) {
        override val key: String get() = "cd:$segmentIndex:$n"
    }

    public object Halfway : VoiceEvent(VoiceCategory.PROGRESS, VoicePriority.INFO, 20_000) {
        override val key: String get() = "half"
    }

    public data class MinutesLeft(val minutes: Int) : VoiceEvent(VoiceCategory.PROGRESS, VoicePriority.INFO, 20_000) {
        override val key: String get() = "left:$minutes"
    }

    public data class Cooldown(val speedTenthsKmh: Int, val early: Boolean) : VoiceEvent(VoiceCategory.FINISH, VoicePriority.SEGMENT, 10_000) {
        override val key: String get() = "cooldown"
    }

    /** Програма завершилась: полотно їде далі на швидкості заминки, зупинка — «Стоп» людини. */
    public object Finished : VoiceEvent(VoiceCategory.FINISH, VoicePriority.SEGMENT, 30_000) {
        override val key: String get() = "finished"
    }

    /** Підвищення утримано: чекає «Підвищити» (L0 чи без пульсу). */
    public data class HoldConfirm(val segmentIndex: Int) : VoiceEvent(VoiceCategory.HOLDS, VoicePriority.SAFETY, 15_000) {
        override val key: String get() = "held:$segmentIndex"
    }

    public object HeartRateLost : VoiceEvent(VoiceCategory.HOLDS, VoicePriority.SAFETY, 15_000) {
        override val key: String get() = "hr-lost"
    }

    /** Ліміт профілю не дав задати сегмент — програма на паузі. */
    public object ProfileLimit : VoiceEvent(VoiceCategory.HOLDS, VoicePriority.SAFETY, 15_000) {
        override val key: String get() = "limit"
    }

    /** Ghost Runner: [gapMeters] > 0 — людина попереду, < 0 — відстає; [kind] — що сталося. */
    public data class Ghost(val gapMeters: Int, val kind: GhostKind = GhostKind.GAP) : VoiceEvent(VoiceCategory.GHOST, VoicePriority.INFO, 8_000) {
        override val key: String get() = "ghost"
    }

    /** Маршрут: підйом [peakIncline] % через [inMeters] м ([clippedTo] — ліміт профілю нижчий). Як зміна сегмента. */
    public data class RouteClimb(val inMeters: Int, val peakIncline: Int, val clippedTo: Int?) :
        VoiceEvent(VoiceCategory.SEGMENTS, VoicePriority.SEGMENT, 15_000) {
        override val key: String get() = "route-climb"
    }

    /** Маршрут пройдено: полотно їде далі. */
    public object RouteFinished : VoiceEvent(VoiceCategory.FINISH, VoicePriority.SEGMENT, 30_000) {
        override val key: String get() = "route-finished"
    }

    /** Вільне тренування: пройдено [km] км. */
    public data class Distance(val km: Int) : VoiceEvent(VoiceCategory.FREE_RUN, VoicePriority.INFO, 20_000) {
        override val key: String get() = "km:$km"
    }

    /** Вільне тренування: минуло [minutes] хв. */
    public data class Elapsed(val minutes: Int) : VoiceEvent(VoiceCategory.FREE_RUN, VoicePriority.INFO, 20_000) {
        override val key: String get() = "min:$minutes"
    }

    /** Подія переходу сегмента: робить застарілими попередження й відлік попереднього. */
    public val isTransition: Boolean get() = this is SegmentStart || this is Cooldown || this is Finished
}

/** Що сталося в змаганні з привидом. */
public enum class GhostKind { GAP, OVERTOOK, OVERTAKEN, GHOST_FINISHED }

/** Мова голосу. [AUTO] — українська, якщо TTS її має, інакше англійська, інакше сигнали. */
public enum class VoiceLanguage(public val code: String, public val uk: String) {
    AUTO("auto", "Автоматично"),
    UK("uk", "Українська"),
    EN("en", "English"),
    TONES("tones", "Лише сигнали"),
    ;

    public companion object {
        public fun parse(code: String?): VoiceLanguage = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

/** Налаштування голосу профілю. [quiet] — «тихий режим»: нічого не озвучується. */
public data class VoiceSettings(
    val quiet: Boolean = false,
    val categories: Set<VoiceCategory> = VoiceCategory.DEFAULTS,
    /** Гучність фраз 0–100 % від гучності музики (той самий потік). */
    val volume: Int = 100,
    val language: VoiceLanguage = VoiceLanguage.AUTO,
    /** Вільне тренування: кожні N хвилин (0 — ні). Кілометри — разом із [VoiceCategory.FREE_RUN]. */
    val freeEveryMinutes: Int = 0,
) {
    public fun allows(e: VoiceEvent): Boolean = !quiet && e.category in categories
}
