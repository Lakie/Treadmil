package io.github.lakie.treadmill.export

/**
 * Одна секунда тренування для експорту (Р8: семпли 1 Гц).
 *
 * @property elapsedSeconds час від початку сесії за лічильником доріжки.
 * @property heartRateBpm 0 — пульсу немає (нагрудний пояс не під'єднано).
 * @property distanceMeters дистанція від початку сесії; null — невідома (записи до версії БД 2).
 */
public data class ExportSample(
    val elapsedSeconds: Int,
    val speedTenthsKmh: Int,
    val inclinePercent: Int,
    val heartRateBpm: Int,
    val distanceMeters: Int?,
)

/**
 * Тренування для експорту — без персональних даних профілю (ім'я, вага, вік сюди не потрапляють).
 *
 * @property startedAtMillis момент старту, мілісекунди epoch (UTC).
 * @property notes короткий опис для `Activity/Notes` у TCX (наприклад, «віртуальний маршрут …»);
 *   null — без нотатки. Персональних даних сюди не кладемо.
 */
public data class ExportSession(
    val startedAtMillis: Long,
    val durationSeconds: Int,
    val distanceMeters: Int,
    val caloriesKcal: Int,
    val avgHeartRateBpm: Int?,
    val maxHeartRateBpm: Int?,
    val samples: List<ExportSample>,
    val notes: String? = null,
) {
    init {
        require(startedAtMillis >= 0) { "startedAtMillis < 0" }
        require(durationSeconds >= 0) { "durationSeconds < 0" }
        require(distanceMeters >= 0) { "distanceMeters < 0" }
        require(caloriesKcal >= 0) { "caloriesKcal < 0" }
    }

    /**
     * Семпли за зростанням часу, без повторів секунди, з від'ємними значеннями, обрізаними до 0.
     *
     * Записи, зроблені до власного лічильника сесії, могли нести сирий лічильник доріжки: хвилини —
     * один байт (переповнення на 256 хв), дистанція — до 25 599 м (BUG-25). Великий відкат назад у
     * порядку запису — переповнення: далі час і дистанція продовжуються від попереднього значення.
     */
    public fun cleanSamples(): List<ExportSample> {
        var timeOffset = 0
        var maxSecond = -1
        var distanceOffset = 0
        var lastDistance = -1
        val unwrapped = samples.filter { it.elapsedSeconds >= 0 }.map { s ->
            var second = s.elapsedSeconds + timeOffset
            if (maxSecond >= 0 && second < maxSecond - BACKWARD_TOLERANCE_S) {
                timeOffset = maxSecond + 1 - s.elapsedSeconds
                second = maxSecond + 1
            }
            maxSecond = maxOf(maxSecond, second)
            val distance = s.distanceMeters?.let { d ->
                var m = d + distanceOffset
                if (lastDistance >= 0 && m < lastDistance - BACKWARD_TOLERANCE_M) {
                    distanceOffset = lastDistance - d
                    m = lastDistance
                }
                lastDistance = maxOf(lastDistance, m)
                m
            }
            s.copy(elapsedSeconds = second, distanceMeters = distance)
        }
        val sorted = unwrapped.sortedBy { it.elapsedSeconds }
        val out = ArrayList<ExportSample>(sorted.size)
        for (s in sorted) {
            if (out.isNotEmpty() && out.last().elapsedSeconds == s.elapsedSeconds) continue
            out += s.copy(
                speedTenthsKmh = s.speedTenthsKmh.coerceAtLeast(0),
                inclinePercent = s.inclinePercent.coerceAtLeast(0),
                heartRateBpm = s.heartRateBpm.coerceAtLeast(0),
                distanceMeters = s.distanceMeters?.coerceAtLeast(0),
            )
        }
        return out
    }

    /**
     * Семпли з дистанцією в кожному (метри від початку, не спадає).
     *
     * - Якщо дистанція відома — береться вона; невідомі між відомими — останнє відоме значення.
     * - Якщо невідома в усіх (старі записи) — інтегруємо швидкість і масштабуємо до підсумкової
     *   дистанції доріжки [distanceMeters], щоб останній семпл збігався з підсумком.
     */
    public fun samplesWithDistance(): List<SampleWithDistance> {
        val clean = cleanSamples()
        if (clean.isEmpty()) return emptyList()
        if (clean.any { it.distanceMeters != null }) {
            var last = 0.0
            return clean.map { s ->
                last = maxOf(last, s.distanceMeters?.toDouble() ?: last)
                SampleWithDistance(s, last)
            }
        }
        val integrated = DoubleArray(clean.size)
        for (i in 1 until clean.size) {
            val dt = clean[i].elapsedSeconds - clean[i - 1].elapsedSeconds
            integrated[i] = integrated[i - 1] + clean[i - 1].speedTenthsKmh / TENTHS_KMH_PER_MPS * dt
        }
        val total = integrated.last()
        val scale = if (total > 0 && distanceMeters > 0) distanceMeters / total else 1.0
        return clean.mapIndexed { i, s -> SampleWithDistance(s, integrated[i] * scale) }
    }

    /** Найбільша швидкість у семплах, м/с. */
    public fun maxSpeedMetersPerSecond(): Double = (samples.maxOfOrNull { it.speedTenthsKmh } ?: 0).coerceAtLeast(0) / TENTHS_KMH_PER_MPS

    public companion object {
        /** Відкат назад, більший за це, — переповнення лічильника, а не дрібна неточність порядку. */
        private const val BACKWARD_TOLERANCE_S = 60
        private const val BACKWARD_TOLERANCE_M = 1_000

        /** 1 м/с = 3,6 км/год = 36 десятих км/год. */
        public const val TENTHS_KMH_PER_MPS: Double = 36.0
    }
}

/** Семпл із дистанцією, обчисленою [ExportSession.samplesWithDistance]. */
public data class SampleWithDistance(val sample: ExportSample, val distanceMeters: Double)
