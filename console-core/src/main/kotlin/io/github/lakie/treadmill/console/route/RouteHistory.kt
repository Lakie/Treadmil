package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import kotlin.math.roundToInt

/**
 * Запис про віртуальний маршрут у тренуванні: «маршрут <назва>», пройдена дистанція маршруту,
 * набір висоти маршруту, частка дистанції, де нахил обрізано лімітом профілю.
 */
public data class RouteRecord(
    val workoutId: Long,
    val routeId: String,
    val title: String,
    /** Пройдено маршрутом, м. */
    val routeMeters: Int,
    /** Повна довжина маршруту, м. */
    val totalMeters: Int,
    /** Набір висоти маршруту на пройденій частині, м (за треком, не за нахилом доріжки). */
    val ascentMeters: Int,
    /** Частка пройденої дистанції, де нахил маршруту вищий за ліміт профілю: 0..100 %. */
    val clippedPercent: Int,
    /** Маршрут керував нахилом (є висоти). */
    val inclineControl: Boolean,
) {
    val finished: Boolean get() = routeMeters >= totalMeters - FINISH_TOLERANCE_M

    /** Рядок для історії. */
    val label: String get() = "маршрут «$title»"

    /**
     * Нотатка для TCX (`Activity/Notes`): позначка віртуального маршруту. GPS-точок з треку в
     * експорті немає навмисно — локацію не вигадуємо, тренування було на доріжці.
     */
    public fun notes(): String = buildString {
        append("Віртуальний маршрут «").append(title).append("» на доріжці (без GPS): ")
        append(RouteEngine.formatKm(routeMeters.toDouble()))
        if (!finished) append(" з ").append(RouteEngine.formatKm(totalMeters.toDouble()))
        append(", набір висоти маршруту ").append(ascentMeters).append(" м")
        if (inclineControl && clippedPercent > 0) append(", нахил обрізано лімітом профілю на ").append(clippedPercent).append(" % дистанції")
        if (!inclineControl) append(", нахил не керувався")
        append('.')
    }

    public companion object {
        private const val FINISH_TOLERANCE_M = 5
    }
}

/**
 * Збирає, що було на маршруті під час сесії; на кінці сесії — [complete]. Маршрут міг завершитись
 * раніше за сесію (кінець маршруту, людина йде далі) — тоді береться останній стан маршруту.
 */
public class RouteRunTracker {
    private var routeId: String? = null
    private var title: String? = null
    private var profile: RouteProfile? = null
    private var startMeters = 0.0
    private var last: RouteStatus? = null

    public fun begin(id: String, name: String, route: RouteProfile, startAtMeters: Double) {
        routeId = id
        title = name
        profile = route
        startMeters = startAtMeters
        last = null
    }

    public fun onStatus(s: RouteStatus) {
        if (s.routeId != null && s.routeId == routeId && s.phase != RoutePhase.IDLE && s.phase != RoutePhase.ARMED) last = s
    }

    /** Кінець сесії: запис для історії (без id тренування — його дасть збереження) або null. */
    public fun complete(): ((Long) -> RouteRecord)? {
        val s = last
        val id = routeId
        val p = profile
        val name = title
        routeId = null
        profile = null
        last = null
        if (s == null || id == null || p == null || name == null) return null
        val covered = (s.distanceMeters - startMeters).coerceAtLeast(0.0)
        if (covered < 1.0) return null
        val clipped = if (covered > 0) (s.clippedMeters / covered * 100).roundToInt().coerceIn(0, 100) else 0
        val ascent = p.ascentBetween(startMeters, s.distanceMeters).roundToInt()
        return { workoutId ->
            RouteRecord(workoutId, id, name, s.distanceMeters.roundToInt(), p.totalMeters.roundToInt(), ascent, clipped, s.inclineControl)
        }
    }
}

/**
 * Таблиця `workout_route` — **додаткова**, як `workout_sample` і `workout_meta`: `user_version` не
 * змінюється, стара збірка після відкату OTA її не бачить; каскадне видалення разом з тренуванням.
 */
public class RouteHistoryStore(private val db: SqlDb) {
    public fun ensureTable() {
        db.exec(CREATE)
    }

    public fun save(r: RouteRecord) {
        db.exec(
            "INSERT OR REPLACE INTO workout_route (workout_id, route_id, title, route_m, total_m, ascent_m, clipped_pct, incline_control) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(r.workoutId, r.routeId, r.title, r.routeMeters, r.totalMeters, r.ascentMeters, r.clippedPercent, if (r.inclineControl) 1 else 0),
        )
    }

    public fun get(workoutId: Long): RouteRecord? = db.query("$SELECT WHERE workout_id = ?", listOf(workoutId.toString()), ::row).firstOrNull()

    /** Записи маршрутів для тренувань профілю: id тренування → запис. */
    public fun forProfile(profileId: Long): Map<Long, RouteRecord> =
        db.query(
            "SELECT r.workout_id, r.route_id, r.title, r.route_m, r.total_m, r.ascent_m, r.clipped_pct, r.incline_control FROM workout_route r JOIN workout w ON w.id = r.workout_id WHERE w.profile_id = ?",
            listOf(profileId.toString()),
            ::row,
        ).associateBy { it.workoutId }

    private fun row(r: SqlRow) = RouteRecord(
        workoutId = r.long(0),
        routeId = r.string(1) ?: "",
        title = r.string(2) ?: "",
        routeMeters = r.long(3).toInt(),
        totalMeters = r.long(4).toInt(),
        ascentMeters = r.long(5).toInt(),
        clippedPercent = r.long(6).toInt(),
        inclineControl = r.long(7) != 0L,
    )

    private companion object {
        const val CREATE = """CREATE TABLE IF NOT EXISTS workout_route (
            workout_id INTEGER PRIMARY KEY REFERENCES workout(id) ON DELETE CASCADE,
            route_id TEXT NOT NULL,
            title TEXT NOT NULL,
            route_m INTEGER NOT NULL,
            total_m INTEGER NOT NULL,
            ascent_m INTEGER NOT NULL,
            clipped_pct INTEGER NOT NULL,
            incline_control INTEGER NOT NULL
        )"""
        const val SELECT = "SELECT workout_id, route_id, title, route_m, total_m, ascent_m, clipped_pct, incline_control FROM workout_route"
    }
}
