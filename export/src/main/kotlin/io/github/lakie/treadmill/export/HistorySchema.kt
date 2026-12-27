package io.github.lakie.treadmill.export

/** Мінімальний доступ до SQLite: `SQLiteDatabase` у :app, JDBC у тестах. */
public interface SqlDb {
    public fun exec(sql: String, args: List<Any?> = emptyList())

    /** Один підготовлений запит на всі рядки (`SQLiteStatement` у :app), без транзакції. */
    public fun execBatch(sql: String, rows: List<List<Any?>>)

    /** [block] в одній транзакції: помилка — відкат усього. */
    public fun <T> inTransaction(block: () -> T): T

    public fun <T> query(sql: String, args: List<String> = emptyList(), row: (SqlRow) -> T): List<T>
}

public interface SqlRow {
    public fun isNull(column: Int): Boolean
    public fun long(column: Int): Long
    public fun string(column: Int): String?
}

/**
 * Схема локальної БД консолі (ADR 0001, Р8).
 *
 * - `profile`, `workout` — як на етапі 3; семпли у форматі v1 — текстом у `workout.samples`
 *   (`сек:швидкість:нахил:пульс;…`), пишемо їх і далі.
 * - `workout_sample` (етап 5) — 1 Гц, з дистанцією, для експорту й ContentProvider. **Додаткова**
 *   таблиця: `user_version` лишається [VERSION] = 1, тож збірка етапу 3 відкриває базу без змін
 *   (відкат OTA, Р7) і просто не бачить нової таблиці. Каскадне видалення семплів працює і в ній:
 *   зовнішні ключі вмикала й та збірка.
 * - [ensureSamples] — з `SQLiteOpenHelper.onOpen` на кожному відкритті, ідемпотентно: створює
 *   таблицю, якщо її немає, і переносить семпли лише тих тренувань, у яких їх ще немає в таблиці
 *   (записані до етапу 5 або старою збіркою після відкату).
 * - Бази з `user_version = 2` (dev-збірки етапу 5 до цього рішення) мають ту саму схему:
 *   `onDowngrade` — без дій, і `SQLiteOpenHelper` сам ставить версію 1.
 */
public object HistorySchema {
    public const val VERSION: Int = 1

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

    private val CREATE_SAMPLE = """CREATE TABLE IF NOT EXISTS workout_sample (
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

    /** Нова БД (`onCreate`). */
    public fun create(db: SqlDb) {
        db.exec(CREATE_PROFILE)
        db.exec(CREATE_WORKOUT)
        db.exec(CREATE_WORKOUT_INDEX)
        ensureSamples(db)
    }

    /**
     * Таблиця семплів і перенесення з `workout.samples` — ідемпотентно, в одній транзакції.
     * @return скільки тренувань перенесено.
     */
    public fun ensureSamples(db: SqlDb): Int = db.inTransaction {
        db.exec(CREATE_SAMPLE)
        val pending = db.query(
            "SELECT id, samples FROM workout w WHERE samples <> '' AND NOT EXISTS (SELECT 1 FROM workout_sample s WHERE s.workout_id = w.id)",
        ) { r -> r.long(0) to (r.string(1) ?: "") }
        for ((id, text) in pending) {
            db.execBatch(INSERT_SAMPLE, LegacySamples.decode(text).map { listOf(id, it.elapsedSeconds, it.speedTenthsKmh, it.inclinePercent, it.heartRateBpm, null) })
        }
        pending.size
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
