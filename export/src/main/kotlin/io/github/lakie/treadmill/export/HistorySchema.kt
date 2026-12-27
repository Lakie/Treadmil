package io.github.lakie.treadmill.export

/** Мінімальний доступ до SQLite: `SQLiteDatabase` у :app, JDBC у тестах. */
public interface SqlDb {
    public fun exec(sql: String, args: List<Any?> = emptyList())

    public fun <T> query(sql: String, args: List<String> = emptyList(), row: (SqlRow) -> T): List<T>
}

public interface SqlRow {
    public fun isNull(column: Int): Boolean
    public fun long(column: Int): Long
    public fun string(column: Int): String?
}

/**
 * Схема локальної БД консолі (ADR 0001, Р8) і покрокові міграції — без втрати даних.
 *
 * - **v1** (етап 3): `profile`, `workout`; семпли — текстом у `workout.samples` (`сек:швидкість:нахил:пульс;…`).
 * - **v2** (етап 5): таблиця `workout_sample` (1 Гц, з дистанцією) — для експорту й ContentProvider.
 *   `workout.samples` лишається і далі заповнюється у форматі v1: так база v2 містить усе, що
 *   читає код v1 (сумісність назад на одну версію, Р7). Записи v1 переносяться в `workout_sample`
 *   з невідомою дистанцією (NULL).
 *
 * Міграції викликає `SQLiteOpenHelper.onUpgrade` (уже в транзакції).
 */
public object HistorySchema {
    public const val VERSION: Int = 2

    public const val T_PROFILE: String = "profile"
    public const val T_WORKOUT: String = "workout"
    public const val T_SAMPLE: String = "workout_sample"

    private val CREATE_PROFILE = """CREATE TABLE profile (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        color INTEGER NOT NULL DEFAULT 0,
        weight_kg INTEGER, age INTEGER, max_hr INTEGER,
        max_speed_tenths INTEGER, max_incline INTEGER,
        pin TEXT
    )"""

    private val CREATE_WORKOUT = """CREATE TABLE workout (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        profile_id INTEGER NOT NULL REFERENCES profile(id) ON DELETE CASCADE,
        started_at INTEGER NOT NULL,
        duration_s INTEGER NOT NULL,
        distance_m INTEGER NOT NULL,
        calories INTEGER NOT NULL,
        avg_speed_tenths INTEGER NOT NULL,
        avg_hr INTEGER, max_hr INTEGER,
        elevation_m INTEGER NOT NULL,
        zones TEXT NOT NULL,
        ended_by_key INTEGER NOT NULL DEFAULT 0,
        samples TEXT NOT NULL
    )"""

    private const val CREATE_WORKOUT_INDEX = "CREATE INDEX workout_profile ON workout(profile_id, started_at)"

    private val CREATE_SAMPLE = """CREATE TABLE workout_sample (
        workout_id INTEGER NOT NULL REFERENCES workout(id) ON DELETE CASCADE,
        second INTEGER NOT NULL,
        speed_tenths INTEGER NOT NULL,
        incline INTEGER NOT NULL,
        hr INTEGER NOT NULL,
        distance_m INTEGER,
        PRIMARY KEY (workout_id, second)
    )"""

    /** Вставка семпла: `workout_id, second, speed_tenths, incline, hr, distance_m`. */
    public const val INSERT_SAMPLE: String =
        "INSERT OR IGNORE INTO workout_sample (workout_id, second, speed_tenths, incline, hr, distance_m) VALUES (?, ?, ?, ?, ?, ?)"

    /** Семпли тренування за часом; колонки — як у [INSERT_SAMPLE] без `workout_id`. */
    public const val SELECT_SAMPLES: String =
        "SELECT second, speed_tenths, incline, hr, distance_m FROM workout_sample WHERE workout_id = ? ORDER BY second"

    /** Нова БД одразу в останній версії. */
    public fun create(db: SqlDb) {
        db.exec(CREATE_PROFILE)
        db.exec(CREATE_WORKOUT)
        db.exec(CREATE_WORKOUT_INDEX)
        db.exec(CREATE_SAMPLE)
    }

    /** Покрокова міграція `from → to`. Дані не видаляються. */
    public fun migrate(db: SqlDb, from: Int, to: Int) {
        require(from in 1..to && to <= VERSION) { "міграція $from → $to не підтримується" }
        var v = from
        while (v < to) {
            when (v) {
                1 -> migrate1to2(db)
            }
            v++
        }
    }

    private fun migrate1to2(db: SqlDb) {
        db.exec(CREATE_SAMPLE)
        val rows = db.query("SELECT id, samples FROM workout") { r -> r.long(0) to (r.string(1) ?: "") }
        for ((id, text) in rows) {
            for (s in LegacySamples.decode(text)) {
                db.exec(INSERT_SAMPLE, listOf(id, s.elapsedSeconds, s.speedTenthsKmh, s.inclinePercent, s.heartRateBpm, null))
            }
        }
    }
}

/** Формат семплів v1 у `workout.samples`: `сек:швидкість:нахил:пульс;…` (пишемо й далі — для коду v1). */
public object LegacySamples {
    public fun encode(samples: List<ExportSample>): String =
        samples.joinToString(";") { "${it.elapsedSeconds}:${it.speedTenthsKmh}:${it.inclinePercent}:${it.heartRateBpm}" }

    /** Пошкоджені частини пропускаються. Дистанції у v1 немає — null. */
    public fun decode(text: String): List<ExportSample> = if (text.isEmpty()) emptyList() else text.split(';').mapNotNull { part ->
        val p = part.split(':')
        if (p.size != 4) return@mapNotNull null
        val n = p.map { it.toIntOrNull() ?: return@mapNotNull null }
        ExportSample(n[0], n[1], n[2], n[3], null)
    }
}
