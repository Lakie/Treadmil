package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.Program
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Параметри обробки треку. Типові — для бігу й ходьби з GPS годинника чи GoPro. */
public data class RouteProcessing(
    /** Крок рівномірної сітки за дистанцією, м. */
    val stepMeters: Double = 5.0,
    /** Ковзне вікно, м: згладжування висоти і відрізок, на якому рахується нахил. */
    val gradeWindowMeters: Double = 60.0,
    /** Викид висоти: відхилення від медіани сусідів (±[outlierRadiusMeters]) більше за це, м. */
    val outlierMeters: Double = 10.0,
    val outlierRadiusMeters: Double = 60.0,
    /** Стрибок GPS: швидкість між точками понад це, м/с (108 км/год) — точку відкинуто. */
    val maxSpeedMps: Double = 30.0,
    /** Стрибок без часу: відстань між сусідніми точками понад це, м — точку відкинуто. */
    val maxJumpMeters: Double = 300.0,
) {
    init {
        require(stepMeters in 1.0..50.0) { "крок сітки $stepMeters" }
        require(gradeWindowMeters in 20.0..400.0) { "вікно нахилу $gradeWindowMeters" }
    }
}

/**
 * Маршрут після обробки — рівномірна сітка за дистанцією (крок [stepMeters]):
 * - дистанція — гаверсинус між точками (або `DistanceMeters` з TCX без GPS);
 * - стрибки GPS (неможлива швидкість) відкинуто; викиди висоти замінено медіаною сусідів;
 * - висота згладжена ковзним середнім на вікні [RouteProcessing.gradeWindowMeters]; нахил — різниця
 *   згладженої висоти на відрізку тієї ж довжини навколо точки; набір висоти — зі згладженої висоти;
 * - час запису (якщо є) — монотонний, стоянки автора видно як стрибок часу на тій самій дистанції.
 *
 * Нахил тут — фізичний, зі знаком (спуск < 0). Обрізання 0..15 % і лімітом профілю — [inclineFor].
 */
public class RouteProfile private constructor(
    public val stepMeters: Double,
    public val totalMeters: Double,
    private val elevation: DoubleArray?,
    private val grade: DoubleArray,
    private val time: DoubleArray?,
    public val ascentMeters: Double,
    public val descentMeters: Double,
    /** Скільки точок відкинуто (стрибки GPS) чи виправлено (викиди висоти). */
    public val fixedPoints: Int,
) {
    public val hasElevation: Boolean get() = elevation != null
    public val hasTime: Boolean get() = time != null
    public val durationSeconds: Double? get() = time?.last()
    public val size: Int get() = grade.size

    /** Найбільший підйом після згладжування, % (0, якщо підйомів немає). */
    public val maxGradePercent: Double = grade.maxOrNull()?.coerceAtLeast(0.0) ?: 0.0

    /** Середня швидкість запису, м/с; null — у треку немає часу. */
    public val averageSpeedMps: Double? get() = time?.last()?.takeIf { it > 0 }?.let { totalMeters / it }

    public fun elevationAt(meters: Double): Double? = elevation?.let { interp(it, meters) }

    /** Нахил зі знаком, %. */
    public fun gradeAt(meters: Double): Double = interp(grade, meters)

    /** Секунда запису, коли автор уперше був на цій дистанції; null — без часу. */
    public fun timeAt(meters: Double): Double? = time?.let { interp(it, meters) }

    /**
     * Швидкість запису на ділянці навколо [meters] (вікно ±[halfWindowMeters]), м/с; null — без часу.
     * Стоянка автора на ділянці дає малу швидкість — відео на ній піде швидше, обмежене rate.
     */
    public fun recordedSpeedAt(meters: Double, halfWindowMeters: Double = 15.0): Double? {
        val t = time ?: return null
        val a = (meters - halfWindowMeters).coerceAtLeast(0.0)
        val b = (meters + halfWindowMeters).coerceAtMost(totalMeters)
        if (b - a < 1.0) return averageSpeedMps
        val dt = interp(t, b) - interp(t, a)
        return if (dt <= 0.05) MAX_RECORDED_MPS else ((b - a) / dt).coerceIn(MIN_RECORDED_MPS, MAX_RECORDED_MPS)
    }

    /** Нахил доріжки з нахилу маршруту: спуски → 0, понад 15 % → 15, далі ліміт профілю. */
    public fun inclineFor(meters: Double, limitPercent: Int?): Int = clampIncline(gradeAt(meters), limitPercent)

    /** Набір висоти між двома дистанціями (за згладженою висотою, з тим самим порогом), м. */
    public fun ascentBetween(from: Double, to: Double): Double {
        val e = elevation ?: return 0.0
        if (to <= from) return 0.0
        val a = (from / stepMeters).roundToInt().coerceIn(0, e.size - 1)
        val b = (to / stepMeters).roundToInt().coerceIn(0, e.size - 1)
        return climb(e, a, b).first
    }

    /** Частка дистанції, де нахил маршруту (після 0..15 %) вищий за [limitPercent]: 0..1. */
    public fun clippedShare(limitPercent: Int?): Double {
        if (limitPercent == null || grade.isEmpty()) return 0.0
        val n = grade.count { clampIncline(it, null) > limitPercent }
        return n.toDouble() / grade.size
    }

    /** Найбільший нахил доріжки на маршруті після 0..15 % і ліміту профілю. */
    public fun maxIncline(limitPercent: Int?): Int = clampIncline(maxGradePercent, limitPercent)

    /**
     * Найближчий підйом попереду: перша точка в межах [horizonMeters] після [meters], де нахил
     * доріжки (без ліміту) ≥ [minIncline], а зараз — нижчий. Повертає відстань до нього і
     * найбільший нахил на цьому підйомі (до кінця підйому або горизонту ще на [horizonMeters]).
     */
    public fun climbAhead(meters: Double, horizonMeters: Double = 400.0, minIncline: Int = 3): ClimbAhead? {
        if (clampIncline(gradeAt(meters), null) >= minIncline) return null
        var x = meters + stepMeters
        val end = minOf(totalMeters, meters + horizonMeters)
        while (x <= end) {
            if (clampIncline(gradeAt(x), null) >= minIncline) {
                var peak = 0
                var y = x
                val peakEnd = minOf(totalMeters, x + horizonMeters)
                while (y <= peakEnd) {
                    val g = clampIncline(gradeAt(y), null)
                    if (g < minIncline - 1) break
                    peak = maxOf(peak, g)
                    y += stepMeters
                }
                return ClimbAhead(x - meters, peak, y - x)
            }
            x += stepMeters
        }
        return null
    }

    /** Профіль висот для графіка: [points] рівномірних точок (дистанція, висота). */
    public fun elevationSeries(points: Int): List<Pair<Double, Double>> {
        val e = elevation ?: return List(points.coerceAtLeast(2)) { i -> totalMeters * i / (points.coerceAtLeast(2) - 1) to 0.0 }
        val n = points.coerceAtLeast(2)
        return List(n) { i ->
            val x = totalMeters * i / (n - 1)
            x to interp(e, x)
        }
    }

    private fun interp(a: DoubleArray, meters: Double): Double {
        if (a.size == 1) return a[0]
        val pos = (meters / stepMeters).coerceIn(0.0, (a.size - 1).toDouble())
        val i = pos.toInt().coerceAtMost(a.size - 2)
        val f = pos - i
        return a[i] + (a[i + 1] - a[i]) * f
    }

    public companion object {
        /** Нахил доріжки: цілі відсотки 0..[MAX_INCLINE] (мінусового немає), далі ліміт профілю. */
        public fun clampIncline(gradePercent: Double, limitPercent: Int?): Int {
            val g = if (gradePercent.isNaN()) 0 else gradePercent.roundToInt().coerceIn(0, MAX_INCLINE)
            return if (limitPercent == null) g else minOf(g, limitPercent.coerceAtLeast(0))
        }

        public const val MAX_INCLINE: Int = Program.MAX_INCLINE
        public const val MIN_RECORDED_MPS: Double = 0.3
        public const val MAX_RECORDED_MPS: Double = 40.0

        /** Маршрут коротший — не маршрут (два сусідні записи GPS на місці). */
        public const val MIN_TOTAL_METERS: Double = 50.0

        private const val EARTH_RADIUS_M = 6_371_008.8

        public fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lon2 - lon1)
            val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }

        /** Обробити розібраний трек. null + причина в [RouteBuild.Failed], якщо маршруту не вийшло. */
        public fun build(track: RawTrack, p: RouteProcessing = RouteProcessing()): RouteBuild {
            val pts = track.points
            // 1. Накопичена дистанція з відкиданням стрибків GPS.
            val dist = ArrayList<Double>(pts.size)
            val kept = ArrayList<TrackPoint>(pts.size)
            var fixed = 0
            // Стрибок GPS може бути й у «якорі» — останній прийнятій точці (холодний старт: перший
            // фікс за кілометри). Якір «непідтверджений», доки до нього не дійшли звичайним кроком.
            // Якщо після нього MAX_REJECTED_IN_ROW точок поспіль — стрибки, але між собою вони
            // узгоджені, викидається якір, а не справжні точки (консенсус сусідів).
            fun isJump(a: TrackPoint, b: TrackPoint, d: Double): Boolean {
                val dtSec = if (a.timeMillis != null && b.timeMillis != null) (b.timeMillis - a.timeMillis) / 1000.0 else null
                return if (dtSec != null && dtSec > 0) d / dtSec > p.maxSpeedMps else d > p.maxJumpMeters
            }
            fun consistent(chain: List<TrackPoint>): Boolean = chain.zipWithNext().all { (a, b) ->
                val d = step(a, b)
                d == null || !isJump(a, b, d)
            }
            val queue = ArrayDeque(pts)
            val rejected = ArrayList<TrackPoint>(MAX_REJECTED_IN_ROW)
            var anchorConfirmed = false
            while (queue.isNotEmpty()) {
                val pt = queue.removeFirst()
                if (kept.isEmpty()) {
                    kept += pt
                    dist += 0.0
                    anchorConfirmed = false
                    continue
                }
                val prev = kept.last()
                val d = step(prev, pt) ?: continue
                val jump = isJump(prev, pt, d)
                if (jump && rejected.size < MAX_REJECTED_IN_ROW) {
                    rejected += pt
                    fixed++
                    continue
                }
                if (jump && !anchorConfirmed && consistent(rejected + pt)) {
                    // Аномальний якір: прибрати його й заново пройти відкинуті точки.
                    kept.removeAt(kept.size - 1)
                    dist.removeAt(dist.size - 1)
                    fixed += 1 - rejected.size
                    queue.addFirst(pt)
                    for (i in rejected.indices.reversed()) queue.addFirst(rejected[i])
                    rejected.clear()
                    anchorConfirmed = kept.isNotEmpty()
                    continue
                }
                anchorConfirmed = !jump
                rejected.clear()
                kept += pt
                dist += dist.last() + d
            }
            val total = dist.last()
            if (total < MIN_TOTAL_METERS) return RouteBuild.Failed("маршрут закороткий: ${total.roundToInt()} м")

            // 2. Час: лише монотонний; дірки — інтерполяцією за дистанцією.
            val rawTime = kept.map { it.timeMillis }
            val times = DoubleArray(kept.size) { Double.NaN }
            val t0 = rawTime.firstOrNull { it != null }
            var timed = 0
            if (t0 != null) {
                var last = Long.MIN_VALUE
                for (i in kept.indices) {
                    val t = rawTime[i] ?: continue
                    if (t < last || t - t0 > MAX_DURATION_MS) continue
                    last = t
                    times[i] = (t - t0) / 1000.0
                    timed++
                }
            }
            val hasTime = timed >= 2 && timed * 2 >= kept.size && (times.lastOrNull { !it.isNaN() } ?: 0.0) >= 1.0
            if (hasTime) fillByDistance(times, dist)

            // 3. Висота: дірки — інтерполяцією, викиди — медіаною сусідів.
            val elev = DoubleArray(kept.size) { kept[it].elevationMeters ?: Double.NaN }
            val withEle = elev.count { !it.isNaN() }
            val hasElevation = withEle >= 2 && withEle * 2 >= kept.size
            if (hasElevation) {
                fillByDistance(elev, dist)
                fixed += removeOutliers(elev, dist, p)
            }

            // 4. Рівномірна сітка за дистанцією.
            val n = (total / p.stepMeters).toInt() + 1
            val gridEle = if (hasElevation) resample(elev, dist, n, p.stepMeters, total) else null
            val gridTime = if (hasTime) resampleFirstArrival(times, dist, n, p.stepMeters, total) else null

            // 5. Висота згладжується ковзним середнім на вікні W; нахил — різниця згладженої висоти
            //    на відрізку W навколо точки (разом — трикутне ядро шириною 2W, без «сходинок»).
            val grade = DoubleArray(n)
            var ascent = 0.0
            var descent = 0.0
            var smoothEle: DoubleArray? = null
            if (gridEle != null) {
                val half = maxOf(1, (p.gradeWindowMeters / 2 / p.stepMeters).roundToInt())
                val se = movingAverage(gridEle, half)
                smoothEle = se
                for (i in 0 until n) {
                    val a = (i - half).coerceAtLeast(0)
                    val b = (i + half).coerceAtMost(n - 1)
                    grade[i] = if (b > a) (se[b] - se[a]) / ((b - a) * p.stepMeters) * 100.0 else 0.0
                }
                val (up, down) = climb(se, 0, n - 1)
                ascent = up
                descent = down
            }
            return RouteBuild.Ok(RouteProfile(p.stepMeters, total, smoothEle, grade, gridTime, ascent, descent, fixed))
        }

        private fun step(a: TrackPoint, b: TrackPoint): Double? = when {
            a.hasPosition && b.hasPosition -> haversineMeters(a.lat!!, a.lon!!, b.lat!!, b.lon!!)
            a.distanceMeters != null && b.distanceMeters != null -> (b.distanceMeters - a.distanceMeters).coerceAtLeast(0.0)
            else -> null
        }

        /** NaN між відомими значеннями — лінійно за дистанцією; на краях — найближче відоме. */
        private fun fillByDistance(v: DoubleArray, dist: List<Double>) {
            var prev = -1
            for (i in v.indices) {
                if (v[i].isNaN()) continue
                if (prev < 0) {
                    for (k in 0 until i) v[k] = v[i]
                } else if (i - prev > 1) {
                    val span = dist[i] - dist[prev]
                    for (k in prev + 1 until i) {
                        val f = if (span > 0) (dist[k] - dist[prev]) / span else (k - prev).toDouble() / (i - prev)
                        v[k] = v[prev] + (v[i] - v[prev]) * f
                    }
                }
                prev = i
            }
            if (prev >= 0) for (k in prev + 1 until v.size) v[k] = v[prev]
        }

        /** Висота, що відхиляється від медіани сусідів за дистанцією більш ніж на поріг, — замінюється медіаною. */
        private fun removeOutliers(e: DoubleArray, dist: List<Double>, p: RouteProcessing): Int {
            val src = e.copyOf()
            var fixed = 0
            var lo = 0
            var hi = 0
            val window = ArrayList<Double>()
            for (i in e.indices) {
                while (dist[i] - dist[lo] > p.outlierRadiusMeters) lo++
                while (hi + 1 < e.size && dist[hi + 1] - dist[i] <= p.outlierRadiusMeters) hi++
                if (hi - lo < MIN_OUTLIER_NEIGHBOURS) continue
                window.clear()
                for (k in lo..hi) if (k != i) window += src[k]
                window.sort()
                val median = window[window.size / 2]
                if (abs(src[i] - median) > p.outlierMeters) {
                    e[i] = median
                    fixed++
                }
            }
            return fixed
        }

        private fun resample(v: DoubleArray, dist: List<Double>, n: Int, step: Double, total: Double): DoubleArray {
            val out = DoubleArray(n)
            var j = 0
            for (i in 0 until n) {
                val x = minOf(i * step, total)
                while (j + 1 < dist.size - 1 && dist[j + 1] < x) j++
                out[i] = segmentValue(v, dist, j, x)
            }
            return out
        }

        /**
         * Час, коли автор **уперше** досяг дистанції: на стоянці (дистанція стоїть, час іде) береться
         * кінець стоянки для наступних точок — відео перескочить стоянку.
         */
        private fun resampleFirstArrival(v: DoubleArray, dist: List<Double>, n: Int, step: Double, total: Double): DoubleArray {
            val out = resample(v, dist, n, step, total)
            for (i in 1 until n) if (out[i] < out[i - 1]) out[i] = out[i - 1]
            return out
        }

        private fun segmentValue(v: DoubleArray, dist: List<Double>, j: Int, x: Double): Double {
            if (dist.size == 1) return v[0]
            val a = dist[j]
            val b = dist[j + 1]
            return if (b > a) v[j] + (v[j + 1] - v[j]) * ((x - a) / (b - a)).coerceIn(0.0, 1.0) else v[j + 1]
        }

        /**
         * Набір і втрата висоти з порогом [CLIMB_THRESHOLD_M]: коливання менші за поріг (шум GPS,
         * що пережив згладжування) не накопичуються, як у годинниках.
         */
        internal fun climb(e: DoubleArray, from: Int, to: Int): Pair<Double, Double> {
            if (to <= from) return 0.0 to 0.0
            var up = 0.0
            var down = 0.0
            var ref = e[from]
            for (i in from + 1..to) {
                val v = e[i]
                if (v >= ref + CLIMB_THRESHOLD_M) {
                    up += v - ref
                    ref = v
                } else if (v <= ref - CLIMB_THRESHOLD_M) {
                    down += ref - v
                    ref = v
                }
            }
            // Хвіст, менший за поріг, — теж набір, якщо ділянка закінчилась вище.
            val tail = e[to] - ref
            if (tail > 0) up += tail else down -= tail
            return up to down
        }

        private const val CLIMB_THRESHOLD_M = 1.0

        private fun movingAverage(v: DoubleArray, half: Int): DoubleArray {
            val out = DoubleArray(v.size)
            val prefix = DoubleArray(v.size + 1)
            for (i in v.indices) prefix[i + 1] = prefix[i] + v[i]
            // На краях вікно звужується симетрично: пряма лишається прямою (без «завалу» нахилу в кінці).
            for (i in v.indices) {
                val h = minOf(half, i, v.size - 1 - i)
                out[i] = (prefix[i + h + 1] - prefix[i - h]) / (2 * h + 1)
            }
            return out
        }

        private const val MAX_REJECTED_IN_ROW = 3
        private const val MIN_OUTLIER_NEIGHBOURS = 4

        /** Запис довший за добу — у часі щось не так; далі час не беремо. */
        private const val MAX_DURATION_MS = 24L * 3600 * 1000
    }
}

/** Підйом попереду: через [inMeters] м, до [peakIncline] % (без ліміту профілю), завдовжки ~[lengthMeters] м. */
public data class ClimbAhead(val inMeters: Double, val peakIncline: Int, val lengthMeters: Double)

public sealed class RouteBuild {
    public data class Ok(val profile: RouteProfile) : RouteBuild()
    public data class Failed(val reason: String) : RouteBuild()
}
