package io.github.lakie.treadmill.console

import io.github.lakie.treadmill.export.ClockSanity
import io.github.lakie.treadmill.export.WallClock

/**
 * Одна секунда тренування (для графіка, історії й експорту).
 *
 * @property distanceMeters дистанція від початку сесії за лічильником доріжки; null — невідома
 * (записи до версії БД 2).
 */
public data class Sample(val second: Int, val speedTenthsKmh: Int, val inclinePercent: Int, val heartRateBpm: Int, val distanceMeters: Int? = null)

/** Підсумок тренування (екран 5.5 і запис в історії). */
public data class WorkoutSummary(
    val startedAtMillis: Long,
    val durationSeconds: Int,
    val distanceMeters: Int,
    /** Зафіксовано до обнулення доріжкою після стопу. */
    val caloriesKcal: Int,
    val avgSpeedTenthsKmh: Int,
    /** null — пульсу не було. */
    val avgHeartRateBpm: Int?,
    val maxHeartRateBpm: Int?,
    val elevationGainMeters: Int,
    /** Секунди в зонах 1–5 (за макс. пульсом профілю на момент стопу). */
    val zoneSeconds: List<Int>,
    val samples: List<Sample>,
    /** Тренування закінчилося вийманням ключа. */
    val endedByKey: Boolean,
    /** Дистанцію (хоч частину) рахував планшет: пульт її не давав. В історію поки не пишеться. */
    val distanceEstimated: Boolean = false,
    /**
     * Годинник мав час з мережі (docs/dev/clock.md). false — R804 без батарейки RTC і без мережі
     * до кінця тренування: [startedAtMillis] — 2011 рік, в історії «час невідомий», у Garmin і в
     * TCX не йде, доки [ClockFixStore] не перерахує початок з [startedMonoMillis].
     */
    val timeKnown: Boolean = true,
    /** Монотонний початок (`elapsedRealtime` цього завантаження), мс. */
    val startedMonoMillis: Long = 0L,
) {
    /** Короткі (< 1 хв і < 100 м) не зберігаються (5.5). */
    val worthSaving: Boolean get() = durationSeconds >= MIN_SECONDS || distanceMeters >= MIN_METERS

    /**
     * «Дані під питанням»: дистанція явно не відповідає швидкості. Середня (дистанція / час) менша
     * за [QUESTIONABLE_SHARE] медіанної швидкості семплів руху. Так виглядав запис 1161: 03:06, 0,01 км
     * на 4,0 км/год. Такий запис у Garmin сам не йде, лише вручну. Рахується із семплів,
     * тож працює й для старих записів в історії.
     */
    val distanceQuestionable: Boolean
        get() {
            val moving = samples.map { it.speedTenthsKmh }.filter { it > 0 }.sorted()
            if (moving.isEmpty() || durationSeconds <= 0) return false
            val median = moving[moving.size / 2]
            val avg = distanceMeters * 36.0 / durationSeconds
            return avg < median * QUESTIONABLE_SHARE
        }

    public companion object {
        public const val MIN_SECONDS: Int = 60
        public const val MIN_METERS: Int = 100

        /** Частка медіанної швидкості, нижче якої середня — «дані під питанням». */
        public const val QUESTIONABLE_SHARE: Double = 0.2
    }
}

/**
 * Запис тренування з телеметрії (Р8: семпли 1 Гц). Сесія — від початку руху до спокою після
 * стопу. Лічильники доріжки після стопу обнуляються (калорії — одразу на 63), тому підсумок
 * тримає найбільші бачені значення. Якщо консоль перезапустилась посеред бігу, запис підхоплює
 * поточні значення з лінку.
 *
 * Нічого не шле на доріжку — лише читає.
 */
public class SessionRecorder(
    /** Монотонний час, мс (`SystemClock.elapsedRealtime` у застосунку): не стрибає разом із годинником. */
    private val monoClock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val clock = WallClock(wallClock, monoClock)
    private var active = false
    private var startedAt = 0L
    private var startedMono = 0L
    private var maxElapsed = 0
    private var maxDistance = 0
    /** Власні монотонні лічильники сесії: лічильники доріжки переповнюються (BUG-25) і скидаються після стопу. */
    private val elapsed = SessionCounter(ELAPSED_MODULUS, MAX_WRAP_STEP_SECONDS)
    private val distance = SessionCounter(DISTANCE_MODULUS, MAX_WRAP_STEP_METERS)
    private var maxCalories = 0
    private var endedByKey = false
    private var distanceEstimated = false
    private var lastSecond = -1
    private var elevationMeters = 0.0
    private val samples = ArrayList<Sample>()

    public val isActive: Boolean get() = active

    /** Копія семплів поточної сесії (для графіка). */
    public fun currentSamples(): List<Sample> = samples.toList()

    public fun liveElevationMeters(): Int = elevationMeters.toInt()

    /**
     * @param maxHeartRate макс. пульс профілю — для зон у підсумку.
     * @return підсумок, коли сесія завершилась на цьому кадрі; інакше null.
     */
    /** Секунди руху поточної сесії (власний лічильник; 0 поза сесією) — для привида. */
    public val elapsedSeconds: Int get() = if (active) maxElapsed else 0

    /** Дистанція поточної сесії, м (власний лічильник; 0 поза сесією). */
    public val distanceMeters: Int get() = if (active) maxDistance else 0

    public fun onTelemetry(t: Telemetry, maxHeartRate: Int = HeartZones.DEFAULT_MAX_HR): WorkoutSummary? {
        if (!t.hasStatus || t.link == LinkStatus.LOST) return null
        if (t.eventCode == Telemetry.EVENT_KEY_REMOVED && active) endedByKey = true
        when {
            !active && t.belt == Belt.MOVING -> begin(t)
            active && (t.belt == Belt.MOVING || t.belt == Belt.BRAKING) -> track(t)
            active && t.belt == Belt.IDLE -> return finish(maxHeartRate)
        }
        return null
    }

    private fun begin(t: Telemetry) {
        active = true
        // Початок — монотонний; настінний рахуємо в кінці: годинник міг узяти час з мережі посеред бігу.
        startedMono = monoClock() - t.elapsedSeconds * 1000L
        startedAt = wallClock() - t.elapsedSeconds * 1000L
        maxElapsed = 0
        maxDistance = 0
        elapsed.start(t.elapsedSeconds)
        distance.start(t.distanceMeters)
        maxCalories = 0
        endedByKey = false
        distanceEstimated = false
        lastSecond = -1
        elevationMeters = 0.0
        samples.clear()
        track(t)
    }

    private fun track(t: Telemetry) {
        // Після стопу доріжка обнуляє калорії, а згодом час і дистанцію: лічильники сесії скидання
        // не рахують, а переповнення (256 хв, 25 600 м) розгортають.
        val second = elapsed.step(t.elapsedSeconds)
        val meters = distance.step(t.distanceMeters)
        if (t.distanceEstimated) distanceEstimated = true
        maxElapsed = maxOf(maxElapsed, second)
        maxDistance = maxOf(maxDistance, meters)
        if (t.belt == Belt.MOVING) maxCalories = maxOf(maxCalories, t.caloriesKcal)
        // Гальмування теж у семплах: інакше останні секунди й метри підсумку не потрапляють у рядки експорту.
        if ((t.belt == Belt.MOVING || t.belt == Belt.BRAKING) && second != lastSecond && second >= 0) {
            val dt = if (lastSecond < 0) 0 else (second - lastSecond).let { if (it in 0..MAX_GAP_SECONDS) it else 0 }
            lastSecond = second
            elevationMeters += t.speedTenthsKmh / 36.0 * dt * t.inclinePercent / 100.0
            samples += Sample(second, t.speedTenthsKmh, t.inclinePercent, t.heartRateBpm, meters)
        }
    }

    private fun finish(maxHeartRate: Int): WorkoutSummary {
        active = false
        val hr = samples.map { it.heartRateBpm }.filter { it > 0 }
        val zones = MutableList(HeartZones.ZONES.size) { 0 }
        for (s in samples) HeartZones.zoneOf(s.heartRateBpm, maxHeartRate)?.let { zones[it.number - 1]++ }
        // Середня = дистанція / час руху, з округленням (201 м за 181 с — 4,0, а не 3,9).
        val avgSpeed = if (maxElapsed > 0) Math.round(maxDistance * 36.0 / maxElapsed).toInt() else 0
        val wallStart = if (ClockSanity.isValid(startedAt)) startedAt else clock.wallAt(startedMono)
        return WorkoutSummary(
            startedAtMillis = wallStart ?: startedAt.coerceAtLeast(0L),
            durationSeconds = maxElapsed,
            distanceMeters = maxDistance,
            caloriesKcal = maxCalories,
            avgSpeedTenthsKmh = avgSpeed,
            avgHeartRateBpm = if (hr.isEmpty()) null else hr.average().toInt(),
            maxHeartRateBpm = hr.maxOrNull(),
            elevationGainMeters = elevationMeters.toInt(),
            zoneSeconds = zones,
            samples = samples.toList(),
            endedByKey = endedByKey,
            distanceEstimated = distanceEstimated,
            timeKnown = wallStart != null,
            startedMonoMillis = startedMono,
        )
    }

    private companion object {
        /** Пропуск у кадрах довший за 5 с у набір висоти не рахуємо (зв'язок переривався). */
        const val MAX_GAP_SECONDS = 5

        /** Хвилини — один байт (b11): 256 × 60 с. Дистанція — b13·100 + b14: 256 × 100 м. */
        const val ELAPSED_MODULUS = 256 * 60
        const val DISTANCE_MODULUS = 256 * 100

        /** Найбільший крок через переповнення, який вважаємо правдоподібним (розрив кадрів). */
        const val MAX_WRAP_STEP_SECONDS = 60
        const val MAX_WRAP_STEP_METERS = 500
    }
}

/**
 * Монотонний лічильник сесії поверх лічильника доріжки з переповненням за модулем [modulus].
 * Приріст уперед додається як є (доріжка — первинне джерело). Відкат назад — або переповнення
 * (якщо через модуль крок не більший за [maxWrapStep]), або скидання після стопу чи збій кадру:
 * тоді значення сесії не змінюється, а відлік продовжується від нового сирого значення.
 */
internal class SessionCounter(private val modulus: Int, private val maxWrapStep: Int) {
    private var last = 0
    private var value = 0

    /** Початок сесії; якщо консоль приєдналась посеред бігу — від поточного значення доріжки. */
    fun start(raw: Int) {
        last = raw.coerceAtLeast(0)
        value = last
    }

    fun step(raw: Int): Int {
        if (raw < 0) return value
        val forward = raw - last
        val wrapped = raw + modulus - last
        when {
            forward >= 0 -> value += forward
            wrapped in 0..maxWrapStep -> value += wrapped
        }
        last = raw
        return value
    }
}

/** Семпли для БД — компактний текст `сек:швидкість:нахил:пульс;…` (кілька тисяч на тренування). */
public object SampleCodec {
    public fun encode(samples: List<Sample>): String =
        samples.joinToString(";") { "${it.second}:${it.speedTenthsKmh}:${it.inclinePercent}:${it.heartRateBpm}" }

    public fun decode(text: String): List<Sample> = text.split(';').mapNotNull { part ->
        val p = part.split(':')
        if (p.size != 4) return@mapNotNull null
        val n = p.map { it.toIntOrNull() ?: return@mapNotNull null }
        Sample(n[0], n[1], n[2], n[3])
    }
}
