package io.github.lakie.treadmill.export

/**
 * Публічний контракт ContentProvider історії (ADR 0001, Р5): лише читання.
 * Authority — `<applicationId>.history`, дозвіл — `<applicationId>.permission.READ_HISTORY` (signature).
 *
 * - `content://<authority>/workouts` — тренування (за замовчуванням новіші першими);
 * - `content://<authority>/workouts/<id>` — одне тренування;
 * - `content://<authority>/workouts/<id>/samples` — семпли 1 Гц;
 * - `content://<authority>/profiles` — профілі: лише `_id` і `name` (без ваги, віку, пульсу, PIN).
 *
 * `selection` — лише `колонка оператор ?` через `AND` (оператори `= != <> < <= > >=`, також
 * `IS NULL`, `IS NOT NULL`); значення — тільки через `selectionArgs`. `sortOrder` — `колонка [ASC|DESC]`
 * через кому. Обмеження — параметр `?limit=N` (1…[MAX_LIMIT]). Усе інше — `IllegalArgumentException`.
 */
public object HistoryContract {
    public const val AUTHORITY_SUFFIX: String = ".history"
    public const val PERMISSION_SUFFIX: String = ".permission.READ_HISTORY"
    public const val PATH_WORKOUTS: String = "workouts"
    public const val PATH_SAMPLES: String = "samples"
    public const val PATH_PROFILES: String = "profiles"
    public const val PARAM_LIMIT: String = "limit"
    public const val MAX_LIMIT: Int = 100_000

    public object Workouts {
        public const val ID: String = "_id"
        public const val PROFILE_ID: String = "profile_id"
        public const val STARTED_AT: String = "started_at"
        public const val DURATION_S: String = "duration_s"
        public const val DISTANCE_M: String = "distance_m"
        public const val CALORIES: String = "calories"
        public const val AVG_SPEED_TENTHS_KMH: String = "avg_speed_tenths_kmh"
        public const val AVG_HEART_RATE: String = "avg_heart_rate_bpm"
        public const val MAX_HEART_RATE: String = "max_heart_rate_bpm"
        public const val ELEVATION_M: String = "elevation_m"
        public const val ENDED_BY_KEY: String = "ended_by_key"
    }

    public object Samples {
        public const val WORKOUT_ID: String = "workout_id"
        public const val SECOND: String = "second"
        public const val SPEED_TENTHS_KMH: String = "speed_tenths_kmh"
        public const val INCLINE_PERCENT: String = "incline_percent"
        public const val HEART_RATE: String = "heart_rate_bpm"
        /** NULL — невідома (записи до версії БД 2). */
        public const val DISTANCE_M: String = "distance_m"
    }

    public object Profiles {
        public const val ID: String = "_id"
        public const val NAME: String = "name"
    }
}

/** Таблиця провайдера: публічна назва колонки → колонка БД (жодних виразів від викликача). */
public class ProviderTable internal constructor(
    internal val from: String,
    internal val columns: LinkedHashMap<String, String>,
    internal val defaultSort: String,
) {
    public val publicColumns: List<String> get() = columns.keys.toList()
}

/** Готовий запит: SQL лише з наших ідентифікаторів, значення — тільки параметрами. */
public class SqlQuery(public val sql: String, public val args: List<String>) {
    override fun toString(): String = "$sql $args"
}

/**
 * Перетворює аргументи `ContentProvider.query` на безпечний SQL. Будь-що, крім відомих колонок,
 * операторів і `?`, відхиляється — SQL-ін'єкції через projection, selection чи sortOrder неможливі.
 */
public object HistoryQueries {
    // Вище за таблиці: ініціалізація object іде згори вниз.
    private val IDENT = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val TERM = Regex("""\s*([A-Za-z_][A-Za-z0-9_]*)\s*(?:(==|=|!=|<>|<=|>=|<|>)\s*\?|(?i:IS)\s+((?i:NOT)\s+)?(?i:NULL))\s*""")
    private val AND = Regex("""(?i:AND)(?=\s)""")
    private val SORT_TERM = Regex("""\s*([A-Za-z_][A-Za-z0-9_]*)(?:\s+((?i:ASC|DESC)))?\s*""")
    private val LIMIT = Regex("[0-9]{1,9}")

    public val WORKOUTS: ProviderTable = table(
        HistorySchema.T_WORKOUT, "started_at DESC",
        HistoryContract.Workouts.ID to "id",
        HistoryContract.Workouts.PROFILE_ID to "profile_id",
        HistoryContract.Workouts.STARTED_AT to "started_at",
        HistoryContract.Workouts.DURATION_S to "duration_s",
        HistoryContract.Workouts.DISTANCE_M to "distance_m",
        HistoryContract.Workouts.CALORIES to "calories",
        HistoryContract.Workouts.AVG_SPEED_TENTHS_KMH to "avg_speed_tenths",
        HistoryContract.Workouts.AVG_HEART_RATE to "avg_hr",
        HistoryContract.Workouts.MAX_HEART_RATE to "max_hr",
        HistoryContract.Workouts.ELEVATION_M to "elevation_m",
        HistoryContract.Workouts.ENDED_BY_KEY to "ended_by_key",
    )

    public val SAMPLES: ProviderTable = table(
        HistorySchema.T_SAMPLE, "second ASC",
        HistoryContract.Samples.WORKOUT_ID to "workout_id",
        HistoryContract.Samples.SECOND to "second",
        HistoryContract.Samples.SPEED_TENTHS_KMH to "speed_tenths",
        HistoryContract.Samples.INCLINE_PERCENT to "incline",
        HistoryContract.Samples.HEART_RATE to "hr",
        HistoryContract.Samples.DISTANCE_M to "distance_m",
    )

    public val PROFILES: ProviderTable = table(
        HistorySchema.T_PROFILE, "id ASC",
        HistoryContract.Profiles.ID to "id",
        HistoryContract.Profiles.NAME to "name",
    )

    /**
     * @param fixed обов'язкові умови з URI (`id`, `workout_id`) — колонка БД → значення.
     * @param limit параметр `limit` з URI або null.
     * @throws IllegalArgumentException невідома колонка, недозволений синтаксис, кількість `?` ≠ аргументів.
     */
    public fun build(
        table: ProviderTable,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
        limit: String? = null,
        fixed: Map<String, Long> = emptyMap(),
    ): SqlQuery {
        val select = (projection?.takeIf { it.isNotEmpty() }?.toList() ?: table.publicColumns).joinToString(", ") { name ->
            val column = table.columns[name] ?: throw IllegalArgumentException("невідома колонка «$name»")
            if (column == name) column else "$column AS $name"
        }
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        for ((column, value) in fixed) {
            require(column in table.columns.values) { "невідома колонка БД «$column»" }
            where += "$column = ?"
            args += value.toString()
        }
        if (!selection.isNullOrBlank()) {
            val (clause, placeholders) = parseSelection(table, selection)
            val given = selectionArgs?.size ?: 0
            require(placeholders == given) { "selection має $placeholders «?», а selectionArgs — $given" }
            where += "($clause)"
            selectionArgs?.let { args += it }
        } else {
            require(selectionArgs.isNullOrEmpty()) { "selectionArgs без selection" }
        }
        val sql = StringBuilder("SELECT ").append(select).append(" FROM ").append(table.from)
        if (where.isNotEmpty()) sql.append(" WHERE ").append(where.joinToString(" AND "))
        sql.append(" ORDER BY ").append(if (sortOrder.isNullOrBlank()) table.defaultSort else parseSort(table, sortOrder))
        if (limit != null) {
            require(LIMIT.matches(limit)) { "limit «$limit»" }
            val n = limit.toInt()
            require(n in 1..HistoryContract.MAX_LIMIT) { "limit $n поза 1…${HistoryContract.MAX_LIMIT}" }
            sql.append(" LIMIT ").append(n)
        }
        return SqlQuery(sql.toString(), args)
    }

    /** @return умова з колонками БД і кількість `?`. */
    private fun parseSelection(table: ProviderTable, selection: String): Pair<String, Int> {
        val parts = ArrayList<String>()
        var placeholders = 0
        var pos = 0
        while (true) {
            val m = TERM.matchAt(selection, pos) ?: throw IllegalArgumentException("selection: недозволений вираз біля позиції $pos")
            val column = column(table, m.groupValues[1])
            val op = m.groups[2]?.value
            parts += if (op != null) {
                placeholders++
                "$column ${if (op == "==") "=" else op} ?"
            } else {
                if (m.groups[3] != null) "$column IS NOT NULL" else "$column IS NULL"
            }
            pos = m.range.last + 1
            if (pos >= selection.length) break
            val and = AND.matchAt(selection, pos) ?: throw IllegalArgumentException("selection: очікується AND біля позиції $pos")
            pos = and.range.last + 1
        }
        return parts.joinToString(" AND ") to placeholders
    }

    private fun parseSort(table: ProviderTable, sortOrder: String): String = sortOrder.split(',').joinToString(", ") { part ->
        val m = SORT_TERM.matchEntire(part) ?: throw IllegalArgumentException("sortOrder: «$part»")
        column(table, m.groupValues[1]) + " " + (m.groups[2]?.value?.uppercase() ?: "ASC")
    }

    private fun column(table: ProviderTable, name: String): String =
        table.columns[name] ?: throw IllegalArgumentException("невідома колонка «$name»")

    private fun table(from: String, defaultSort: String, vararg columns: Pair<String, String>): ProviderTable {
        columns.forEach { (p, c) -> check(IDENT.matches(p) && IDENT.matches(c)) }
        return ProviderTable(from, linkedMapOf(*columns), defaultSort)
    }
}
