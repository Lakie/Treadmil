package io.github.lakie.treadmill.console.voice

import io.github.lakie.treadmill.console.SegmentKind
import kotlin.math.abs

/**
 * Тексти фраз: українською (основна) і англійською (якщо в TTS планшета немає української),
 * і тон для режиму «лише сигнали». Числа — цифрами (TTS читає їх сам), відмінки — за числом.
 */
public object VoiceText {
    public fun uk(e: VoiceEvent): String = when (e) {
        is VoiceEvent.SegmentSoon -> "Через ${e.secondsLeft} ${plural(e.secondsLeft, "секунду", "секунди", "секунд")}: " +
            "швидкість ${speedUk(e.speedTenthsKmh)}, нахил ${e.inclinePercent} ${plural(e.inclinePercent, "відсоток", "відсотки", "відсотків")}" +
            if (e.needsConfirm) ", після підтвердження." else "."
        is VoiceEvent.SegmentStart -> {
            val what = e.label ?: kindUk(e.kind)
            when {
                e.number != null && e.total != null -> "Інтервал ${e.number} з ${e.total}, $what."
                e.kind == SegmentKind.WARMUP -> "Розминка, $what."
                e.kind == SegmentKind.RECOVERY -> "Відновлення, $what."
                else -> "${what.replaceFirstChar { it.uppercase() }}."
            }
        }
        is VoiceEvent.Countdown -> COUNT_UK.getOrElse(e.n) { e.n.toString() }
        VoiceEvent.Halfway -> "Половина тренування."
        is VoiceEvent.MinutesLeft -> "${plural(e.minutes, "Залишилась", "Залишилось", "Залишилось")} ${e.minutes} ${plural(e.minutes, "хвилина", "хвилини", "хвилин")}."
        is VoiceEvent.Cooldown -> (if (e.early) "Легка заминка" else "Заминка") + ", швидкість ${speedUk(e.speedTenthsKmh)}."
        VoiceEvent.Finished -> "Тренування завершено. Полотно їде далі, зупинка кнопкою «Стоп»."
        is VoiceEvent.HoldConfirm -> "Підвищення чекає на ваше підтвердження."
        VoiceEvent.HeartRateLost -> "Немає сигналу пульсу. Навантаження не підвищується."
        VoiceEvent.ProfileLimit -> "Ліміт профілю. Програма на паузі."
        is VoiceEvent.Ghost -> {
            val gap = when {
                e.gapMeters > 0 -> "Попереду на ${e.gapMeters} ${plural(e.gapMeters, "метр", "метри", "метрів")}."
                e.gapMeters < 0 -> "Відстаєте на ${-e.gapMeters} ${plural(-e.gapMeters, "метр", "метри", "метрів")}."
                else -> "Поруч із суперником."
            }
            when (e.kind) {
                GhostKind.GAP -> gap
                GhostKind.OVERTOOK -> "Ви обігнали суперника."
                GhostKind.OVERTAKEN -> "Суперник обігнав вас."
                GhostKind.GHOST_FINISHED -> "Суперник фінішував. $gap"
            }
        }
        is VoiceEvent.RouteClimb -> "Попереду підйом ${e.peakIncline} ${plural(e.peakIncline, "відсоток", "відсотки", "відсотків")} " +
            "через ${e.inMeters} ${plural(e.inMeters, "метр", "метри", "метрів")}" +
            (e.clippedTo?.let { ", ліміт профілю $it ${plural(it, "відсоток", "відсотки", "відсотків")}." } ?: ".")
        VoiceEvent.RouteFinished -> "Маршрут пройдено. Полотно їде далі, заминка чи кнопка «Стоп»."
        is VoiceEvent.Distance -> "${e.km} ${plural(e.km, "кілометр", "кілометри", "кілометрів")}."
        is VoiceEvent.Elapsed -> "${e.minutes} ${plural(e.minutes, "хвилина", "хвилини", "хвилин")}."
    }

    public fun en(e: VoiceEvent): String = when (e) {
        is VoiceEvent.SegmentSoon -> "In ${en(e.secondsLeft, "second")}: speed ${speedEn(e.speedTenthsKmh)}, incline ${e.inclinePercent} percent" +
            if (e.needsConfirm) ", after you confirm." else "."
        is VoiceEvent.SegmentStart -> when {
            e.number != null && e.total != null -> "Interval ${e.number} of ${e.total}."
            e.kind == SegmentKind.WARMUP -> "Warm up."
            e.kind == SegmentKind.RECOVERY -> "Recovery."
            else -> "Main part."
        }
        is VoiceEvent.Countdown -> COUNT_EN.getOrElse(e.n) { e.n.toString() }
        VoiceEvent.Halfway -> "Halfway."
        is VoiceEvent.MinutesLeft -> "${en(e.minutes, "minute")} left."
        is VoiceEvent.Cooldown -> "Cool down, speed ${speedEn(e.speedTenthsKmh)}."
        VoiceEvent.Finished -> "Workout complete. The belt keeps moving, press Stop to stop."
        is VoiceEvent.HoldConfirm -> "The increase is waiting for your confirmation."
        VoiceEvent.HeartRateLost -> "No heart rate signal. The load will not increase."
        VoiceEvent.ProfileLimit -> "Profile limit. The program is paused."
        is VoiceEvent.Ghost -> {
            val gap = when {
                e.gapMeters > 0 -> "${en(e.gapMeters, "meter")} ahead."
                e.gapMeters < 0 -> "${en(-e.gapMeters, "meter")} behind."
                else -> "Level with your ghost."
            }
            when (e.kind) {
                GhostKind.GAP -> gap
                GhostKind.OVERTOOK -> "You passed your ghost."
                GhostKind.OVERTAKEN -> "Your ghost passed you."
                GhostKind.GHOST_FINISHED -> "Your ghost has finished. $gap"
            }
        }
        is VoiceEvent.RouteClimb -> "Climb of ${e.peakIncline} percent in ${en(e.inMeters, "meter")}" +
            (e.clippedTo?.let { ", profile limit $it percent." } ?: ".")
        VoiceEvent.RouteFinished -> "Route complete. The belt keeps moving, cool down or press Stop."
        is VoiceEvent.Distance -> "${en(e.km, "kilometer")}."
        is VoiceEvent.Elapsed -> "${en(e.minutes, "minute")}."
    }

    /** Тон для режиму «лише сигнали»; null — подія інформаційна, без фрази сигнал нічого не каже. */
    public fun tone(e: VoiceEvent): VoiceTone? = when (e) {
        is VoiceEvent.Countdown -> VoiceTone.SHORT
        is VoiceEvent.SegmentSoon -> VoiceTone.DOUBLE
        is VoiceEvent.RouteClimb -> VoiceTone.DOUBLE
        is VoiceEvent.SegmentStart, is VoiceEvent.Cooldown, VoiceEvent.Finished, VoiceEvent.RouteFinished -> VoiceTone.LONG
        is VoiceEvent.HoldConfirm, VoiceEvent.HeartRateLost, VoiceEvent.ProfileLimit -> VoiceTone.ALERT
        else -> null
    }

    /** 6,5 → «6,5 кілометра на годину»; 6,0 → «6 кілометрів на годину». */
    public fun speedUk(tenths: Int): String {
        val whole = tenths / 10
        val frac = tenths % 10
        return if (frac == 0) "$whole ${plural(whole, "кілометр", "кілометри", "кілометрів")} на годину" else "$whole,$frac кілометра на годину"
    }

    private fun speedEn(tenths: Int): String = if (tenths % 10 == 0) "${en(tenths / 10, "kilometer")} per hour" else "${tenths / 10}.${tenths % 10} kilometers per hour"

    /** Англійська однина лише для 1: «1 minute», «2 minutes», «0 minutes». */
    private fun en(n: Int, word: String): String = "$n ${if (n == 1) word else word + "s"}"

    private fun kindUk(k: SegmentKind): String = when (k) {
        SegmentKind.WARMUP -> "розминка"
        SegmentKind.WORK -> "основна частина"
        SegmentKind.RECOVERY -> "відновлення"
        SegmentKind.COOLDOWN -> "заминка"
    }

    /** Українські відмінки за числом: 1 секунду, 2 секунди, 5 секунд (11–14 — «секунд»). */
    public fun plural(n: Int, one: String, few: String, many: String): String {
        val a = abs(n)
        val d = a % 10
        val dd = a % 100
        return when {
            dd in 11..14 -> many
            d == 1 -> one
            d in 2..4 -> few
            else -> many
        }
    }

    private val COUNT_UK = mapOf(1 to "Один", 2 to "Два", 3 to "Три")
    private val COUNT_EN = mapOf(1 to "One", 2 to "Two", 3 to "Three")
}
