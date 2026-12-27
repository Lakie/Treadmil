package io.github.lakie.treadmill.console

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
) {
    /** Короткі (< 1 хв і < 100 м) не зберігаються (5.5). */
    val worthSaving: Boolean get() = durationSeconds >= MIN_SECONDS || distanceMeters >= MIN_METERS

    public companion object {
        public const val MIN_SECONDS: Int = 60
        public const val MIN_METERS: Int = 100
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
public class SessionRecorder(private val wallClock: () -> Long = System::currentTimeMillis) {
    private var active = false
    private var startedAt = 0L
    private var maxElapsed = 0
    private var maxDistance = 0
    private var maxCalories = 0
    private var endedByKey = false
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
        startedAt = wallClock() - t.elapsedSeconds * 1000L
        maxElapsed = 0
        maxDistance = 0
        maxCalories = 0
        endedByKey = false
        lastSecond = -1
        elevationMeters = 0.0
        samples.clear()
        track(t)
    }

    private fun track(t: Telemetry) {
        // Після стопу доріжка обнуляє калорії, а згодом час і дистанцію — тримаємо максимум.
        maxElapsed = maxOf(maxElapsed, t.elapsedSeconds)
        maxDistance = maxOf(maxDistance, t.distanceMeters)
        if (t.belt == Belt.MOVING) maxCalories = maxOf(maxCalories, t.caloriesKcal)
        if (t.belt == Belt.MOVING && t.elapsedSeconds != lastSecond && t.elapsedSeconds >= 0) {
            val dt = if (lastSecond < 0) 0 else (t.elapsedSeconds - lastSecond).let { if (it in 0..MAX_GAP_SECONDS) it else 0 }
            lastSecond = t.elapsedSeconds
            elevationMeters += t.speedTenthsKmh / 36.0 * dt * t.inclinePercent / 100.0
            samples += Sample(t.elapsedSeconds, t.speedTenthsKmh, t.inclinePercent, t.heartRateBpm, t.distanceMeters)
        }
    }

    private fun finish(maxHeartRate: Int): WorkoutSummary {
        active = false
        val hr = samples.map { it.heartRateBpm }.filter { it > 0 }
        val zones = MutableList(HeartZones.ZONES.size) { 0 }
        for (s in samples) HeartZones.zoneOf(s.heartRateBpm, maxHeartRate)?.let { zones[it.number - 1]++ }
        val avgSpeed = if (maxElapsed > 0) (maxDistance * 36L / maxElapsed).toInt() else 0
        return WorkoutSummary(
            startedAtMillis = startedAt,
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
        )
    }

    private companion object {
        /** Пропуск у кадрах довший за 5 с у набір висоти не рахуємо (зв'язок переривався). */
        const val MAX_GAP_SECONDS = 5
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
