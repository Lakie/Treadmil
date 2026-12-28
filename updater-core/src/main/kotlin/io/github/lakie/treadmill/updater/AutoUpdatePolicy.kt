package io.github.lakie.treadmill.updater

/**
 * Нічне вікно автооновлення в хвилинах від півночі місцевого часу; може переходити через північ
 * (наприклад, 23:00–04:00). [startMinute] == [endMinute] — вікна немає (жодна хвилина не входить).
 */
public data class InstallWindow(val startMinute: Int, val endMinute: Int) {
    init {
        require(startMinute in 0 until DAY && endMinute in 0 until DAY) { "вікно поза добою: $startMinute–$endMinute" }
    }

    public operator fun contains(minuteOfDay: Int): Boolean = when {
        startMinute == endMinute -> false
        startMinute < endMinute -> minuteOfDay in startMinute until endMinute
        else -> minuteOfDay >= startMinute || minuteOfDay < endMinute
    }

    /** «02:00–05:00». */
    public fun label(): String = "${hm(startMinute)}–${hm(endMinute)}"

    public companion object {
        public const val DAY: Int = 24 * 60
        public val DEFAULT: InstallWindow = InstallWindow(2 * 60, 5 * 60)

        public fun hm(minute: Int): String = "%02d:%02d".format(minute / 60, minute % 60)

        /** «HH:MM» → хвилини; null — не розібрано. */
        public fun parse(text: String): Int? {
            val p = text.trim().split(':')
            if (p.size != 2) return null
            val h = p[0].toIntOrNull() ?: return null
            val m = p[1].toIntOrNull() ?: return null
            return if (h in 0..23 && m in 0..59) h * 60 + m else null
        }
    }
}

/**
 * Що каже консоль (`:app`, головний процес) про людину й тренування. null замість усього стану —
 * консоль не відповіла: стан невідомий.
 * @property idleMillis скільки минуло від останнього дотику до екрана консолі (або від старту
 *   консолі, якщо дотиків ще не було).
 * @property blocker інша причина не ставити (наприклад, маршрут), текстом для журналу; null — немає.
 */
public data class ConsoleActivity(
    val sessionActive: Boolean,
    val programActive: Boolean,
    val idleMillis: Long,
    val blocker: String? = null,
)

/** Усе, що потрібно для рішення «ставити зараз без людини». */
public data class AutoConditions(
    val deviceOwner: Boolean,
    val enabled: Boolean,
    val window: InstallWindow,
    val minuteOfDay: Int,
    /** Гейт доріжки зі свіжих кадрів `:link` (або зонда порту, коли сервіс не тримає порт). */
    val gate: TreadmillGate,
    val console: ConsoleActivity?,
    /**
     * Годинник має час з мережі (`ClockSanity`, docs/dev/clock.md). Без батарейки RTC після
     * ввімкнення там 2011 рік: вікно встановлення й «хвилини спокою» тоді нічого не значать.
     */
    val clockValid: Boolean = true,
)

public sealed class AutoDecision {
    public data object Allowed : AutoDecision()

    public data class Postponed(val reason: String) : AutoDecision()
}

/**
 * Автооновлення без підтвердження (`docs/dev/auto-update.md`): лише коли **всі** умови разом.
 * Будь-яка невизначеність — «не ставити»: немає кадрів, лінк чи консоль не відповідають, емулятор
 * (стан справжнього полотна невідомий). Рішення лише дозволяє чи відкладає встановлення —
 * доріжці нічого не шле.
 */
public object AutoUpdatePolicy {
    public const val MIN_IDLE_MILLIS: Long = 15 * 60 * 1000L
    public const val CLOCK_NOT_SYNCED: String = "годинник не синхронізовано"

    public fun decide(c: AutoConditions): AutoDecision {
        val reason = when {
            !c.deviceOwner -> "агент не власник пристрою"
            !c.enabled -> "автооновлення вимкнено"
            !c.clockValid -> CLOCK_NOT_SYNCED
            c.minuteOfDay !in c.window -> "поза вікном ${c.window.label()}"
            c.gate == TreadmillGate.BUSY -> "полотно рухалось або стан доріжки невідомий"
            c.gate == TreadmillGate.NO_FRAMES -> "немає кадрів доріжки — спокій полотна не підтверджено"
            c.console == null -> "консоль не відповідає"
            c.console.sessionActive -> "було тренування"
            c.console.programActive -> "іде програма"
            c.console.blocker != null -> c.console.blocker
            c.console.idleMillis < MIN_IDLE_MILLIS -> "дотик до екрана ${c.console.idleMillis / 60_000} хв тому (потрібно ≥ ${MIN_IDLE_MILLIS / 60_000})"
            else -> null
        }
        return if (reason == null) AutoDecision.Allowed else AutoDecision.Postponed(reason)
    }
}
