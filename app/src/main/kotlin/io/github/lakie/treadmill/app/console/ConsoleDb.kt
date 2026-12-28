package io.github.lakie.treadmill.app.console

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import io.github.lakie.treadmill.console.ClockFixStore
import io.github.lakie.treadmill.console.FixedWorkout
import io.github.lakie.treadmill.console.HistoryEntry
import io.github.lakie.treadmill.console.HistoryStore
import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.ProfileStore
import io.github.lakie.treadmill.console.Sample
import io.github.lakie.treadmill.console.SampleCodec
import io.github.lakie.treadmill.console.WorkoutSummary
import io.github.lakie.treadmill.console.library.WorkoutLibraryStore
import io.github.lakie.treadmill.export.HistorySchema
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import io.github.lakie.treadmill.garmin.GarminOutboxStore

/**
 * Локальна БД консолі (ADR 0001, Р8): профілі, історія тренувань, семпли 1 Гц. Звичайний
 * SQLiteOpenHelper замість Room — див. docs/dev/ui.md («Чому не Room»). Схема — у `:export`
 * ([HistorySchema], з тестами на JVM): `user_version` завжди 1, таблиця семплів додається в [onOpen]. Одна на процес: її ділять консоль і [HistoryProvider].
 */
internal class ConsoleDb private constructor(context: Context) : SQLiteOpenHelper(context, NAME, null, HistorySchema.VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        HistorySchema.create(AndroidSqlDb(db))
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Версія 1 — єдина: нові таблиці додаються ідемпотентно в onOpen, user_version не росте,
        // щоб попередня збірка відкривала базу після відкату OTA (Р7).
    }

    /**
     * Без дій: схема та сама. Так dev-бази з `user_version = 2` (етап 5 до рішення про відкат)
     * повертаються до 1 (SQLiteOpenHelper ставить версію сам), і майбутній відкат не падає.
     */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** Таблиці семплів, черги Garmin і бібліотеки тренувань, перенесення тренувань без семплів — на кожному відкритті, ідемпотентно. */
    override fun onOpen(db: SQLiteDatabase) {
        if (!db.isReadOnly) {
            HistorySchema.ensureSamples(AndroidSqlDb(db))
            // Тренування з невідомим часом (годинник без RTC, docs/dev/clock.md) — теж додаткова таблиця.
            ClockFixStore(AndroidSqlDb(db)).ensureTable()
            // Черга Garmin — теж додаткова таблиця (user_version не змінюється).
            GarminOutboxStore(AndroidSqlDb(db)).ensureTable()
            // Бібліотека тренувань — теж додаткові таблиці (docs/programs/workout-library.md).
            WorkoutLibraryStore(AndroidSqlDb(db)).ensureTables()
            // Привид: програма тренування й результат змагання — додаткова таблиця (docs/dev/ghost-runner.md).
            io.github.lakie.treadmill.console.ghost.GhostStore(AndroidSqlDb(db)).ensureTable()
            // Голосовий тренер: налаштування на профіль — додаткова таблиця (docs/dev/voice-coach.md).
            io.github.lakie.treadmill.console.voice.VoiceSettingsStore(AndroidSqlDb(db)).ensureTables()
            // Віртуальні маршрути: який маршрут, підйом, частка обрізаного нахилу (docs/dev/virtual-routes.md).
            io.github.lakie.treadmill.console.route.RouteHistoryStore(AndroidSqlDb(db)).ensureTable()
        }
    }

    companion object {
        const val NAME = "console.db"

        @Volatile
        private var instance: ConsoleDb? = null

        @Synchronized
        fun get(context: Context): ConsoleDb = instance ?: ConsoleDb(context.applicationContext).also { instance = it }

        /**
         * Відкрити базу у фоні на старті процесу: перше відкриття може переносити семпли. Якщо UI
         * звернеться раніше, він дочекається того самого відкриття (getWritableDatabase синхронізований).
         */
        fun warmUp(context: Context) {
            val db = get(context)
            Thread({
                try {
                    db.writableDatabase
                } catch (e: RuntimeException) {
                    Log.w("ConsoleDb", "відкриття БД", e)
                }
            }, "console-db-open").start()
        }
    }
}

/** [SqlDb] поверх Android SQLite — для схеми й міграцій з `:export`. */
internal class AndroidSqlDb(private val db: SQLiteDatabase) : SqlDb {
    override fun exec(sql: String, args: List<Any?>) {
        if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
    }

    override fun execBatch(sql: String, rows: List<List<Any?>>) {
        if (rows.isEmpty()) return
        db.compileStatement(sql).use { st ->
            for (row in rows) {
                st.clearBindings()
                row.forEachIndexed { i, v ->
                    when (v) {
                        null -> st.bindNull(i + 1)
                        is Long -> st.bindLong(i + 1, v)
                        is Int -> st.bindLong(i + 1, v.toLong())
                        is String -> st.bindString(i + 1, v)
                        else -> throw IllegalArgumentException("тип ${v.javaClass.simpleName}")
                    }
                }
                st.executeInsert()
            }
        }
    }

    override fun <T> inTransaction(block: () -> T): T {
        // Вкладені транзакції SQLite на Android підтримує (onCreate уже в транзакції).
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    override fun <T> query(sql: String, args: List<String>, row: (SqlRow) -> T): List<T> =
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            val r = object : SqlRow {
                override fun isNull(column: Int): Boolean = c.isNull(column)
                override fun long(column: Int): Long = c.getLong(column)
                override fun string(column: Int): String? = c.getString(column)
            }
            buildList { while (c.moveToNext()) add(row(r)) }
        }
}

internal class SqlProfileStore(private val db: ConsoleDb, private val prefs: SharedPreferences) : ProfileStore {
    override fun all(): List<Profile> = db.readableDatabase.query("profile", null, null, null, null, null, "id").use { c ->
        buildList { while (c.moveToNext()) add(c.profile()) }
    }

    override fun upsert(profile: Profile): Long {
        val v = ContentValues().apply {
            put("name", profile.name)
            put("color", profile.colorIndex)
            putOrNull("weight_kg", profile.weightKg)
            putOrNull("age", profile.age)
            putOrNull("max_hr", profile.maxHeartRateOverride)
            putOrNull("max_speed_tenths", profile.maxSpeedTenthsKmh)
            putOrNull("max_incline", profile.maxInclinePercent)
            if (profile.pin == null) putNull("pin") else put("pin", profile.pin)
        }
        val w = db.writableDatabase
        return if (profile.id > 0) {
            w.update("profile", v, "id = ?", arrayOf(profile.id.toString()))
            profile.id
        } else {
            w.insertOrThrow("profile", null, v)
        }
    }

    override fun delete(id: Long) {
        db.writableDatabase.delete("profile", "id = ?", arrayOf(id.toString()))
    }

    override var lastSelectedId: Long?
        get() = if (prefs.contains(KEY_LAST)) prefs.getLong(KEY_LAST, 0) else null
        set(value) {
            prefs.edit().apply { if (value == null) remove(KEY_LAST) else putLong(KEY_LAST, value) }.apply()
        }

    private fun Cursor.profile() = Profile(
        id = getLong(getColumnIndexOrThrow("id")),
        name = getString(getColumnIndexOrThrow("name")),
        colorIndex = getInt(getColumnIndexOrThrow("color")),
        weightKg = intOrNull("weight_kg"),
        age = intOrNull("age"),
        maxHeartRateOverride = intOrNull("max_hr"),
        maxSpeedTenthsKmh = intOrNull("max_speed_tenths"),
        maxInclinePercent = intOrNull("max_incline"),
        pin = getColumnIndexOrThrow("pin").let { if (isNull(it)) null else getString(it) },
    )

    private companion object {
        const val KEY_LAST = "last_profile"
    }
}

/**
 * Історія в SQLite. Семпли — у `workout_sample` (з дистанцією); у `workout.samples` дублюємо їх у
 * форматі v1, щоб збірка етапу 3 після відкату OTA бачила графіки (Р7).
 *
 * @param onChange після запису чи видалення — сповістити спостерігачів ContentProvider.
 */
internal class SqlHistoryStore(private val db: ConsoleDb, private val onChange: () -> Unit = {}) : HistoryStore {
    override fun save(profileId: Long, summary: WorkoutSummary): Long {
        val v = ContentValues().apply {
            put("profile_id", profileId)
            put("started_at", summary.startedAtMillis)
            put("duration_s", summary.durationSeconds)
            put("distance_m", summary.distanceMeters)
            put("calories", summary.caloriesKcal)
            put("avg_speed_tenths", summary.avgSpeedTenthsKmh)
            putOrNull("avg_hr", summary.avgHeartRateBpm)
            putOrNull("max_hr", summary.maxHeartRateBpm)
            put("elevation_m", summary.elevationGainMeters)
            put("zones", summary.zoneSeconds.joinToString(","))
            put("ended_by_key", if (summary.endedByKey) 1 else 0)
            put("samples", SampleCodec.encode(summary.samples))
        }
        val w = db.writableDatabase
        w.beginTransaction()
        val id = try {
            val id = w.insertOrThrow(HistorySchema.T_WORKOUT, null, v)
            w.compileStatement(HistorySchema.INSERT_SAMPLE).use { st ->
                for (s in summary.samples) {
                    st.clearBindings()
                    st.bindLong(1, id)
                    st.bindLong(2, s.second.toLong())
                    st.bindLong(3, s.speedTenthsKmh.toLong())
                    st.bindLong(4, s.inclinePercent.toLong())
                    st.bindLong(5, s.heartRateBpm.toLong())
                    val d = s.distanceMeters
                    if (d == null) st.bindNull(6) else st.bindLong(6, d.toLong())
                    st.executeInsert()
                }
            }
            // Годинник без часу з мережі до кінця тренування (docs/dev/clock.md): позначка + монотонний початок.
            if (!summary.timeKnown) ClockFixStore(AndroidSqlDb(w)).markUnknown(id, summary.startedMonoMillis, BootId.current)
            w.setTransactionSuccessful()
            id
        } finally {
            w.endTransaction()
        }
        onChange()
        return id
    }

    override fun list(profileId: Long): List<HistoryEntry> =
        db.readableDatabase.rawQuery("$SELECT_WORKOUT WHERE w.profile_id = ? ORDER BY w.started_at DESC LIMIT 200", arrayOf(profileId.toString())).use { c ->
            buildList { while (c.moveToNext()) add(c.entry(withSamples = false)) }
        }

    override fun get(id: Long): HistoryEntry? =
        db.readableDatabase.rawQuery("$SELECT_WORKOUT WHERE w.id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) c.entry(withSamples = true) else null
        }

    /**
     * Годинник став валідним: перерахувати початок тренувань з невідомим часом цього
     * завантаження (docs/dev/clock.md). @return виправлені — їх можна слати в Garmin і в TCX.
     */
    fun fixClock(nowWall: Long, nowMono: Long): List<FixedWorkout> {
        // fix — в одній транзакції (AndroidSqlDb.inTransaction).
        val fixed = ClockFixStore(AndroidSqlDb(db.writableDatabase)).fix(nowWall, nowMono, BootId.current)
        if (fixed.isNotEmpty()) onChange()
        return fixed
    }

    override fun delete(id: Long) {
        // Семпли видаляє ON DELETE CASCADE.
        db.writableDatabase.delete(HistorySchema.T_WORKOUT, "id = ?", arrayOf(id.toString()))
        onChange()
    }

    private fun samples(workoutId: Long): List<Sample> =
        db.readableDatabase.rawQuery(HistorySchema.SELECT_SAMPLES, arrayOf(workoutId.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(Sample(c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3), if (c.isNull(4)) null else c.getInt(4)))
            }
        }

    private fun Cursor.entry(withSamples: Boolean): HistoryEntry {
        val id = getLong(getColumnIndexOrThrow("id"))
        return HistoryEntry(
            id = id,
            profileId = getLong(getColumnIndexOrThrow("profile_id")),
            summary = WorkoutSummary(
                startedAtMillis = getLong(getColumnIndexOrThrow("started_at")),
                durationSeconds = getInt(getColumnIndexOrThrow("duration_s")),
                distanceMeters = getInt(getColumnIndexOrThrow("distance_m")),
                caloriesKcal = getInt(getColumnIndexOrThrow("calories")),
                avgSpeedTenthsKmh = getInt(getColumnIndexOrThrow("avg_speed_tenths")),
                avgHeartRateBpm = intOrNull("avg_hr"),
                maxHeartRateBpm = intOrNull("max_hr"),
                elevationGainMeters = getInt(getColumnIndexOrThrow("elevation_m")),
                zoneSeconds = getString(getColumnIndexOrThrow("zones")).split(',').mapNotNull { it.toIntOrNull() },
                samples = if (withSamples) samples(id) else emptyList(),
                endedByKey = getInt(getColumnIndexOrThrow("ended_by_key")) != 0,
                timeKnown = getInt(getColumnIndexOrThrow("time_unknown")) == 0,
            ),
        )
    }

    private companion object {
        val SELECT_WORKOUT = "SELECT w.*, EXISTS (SELECT 1 FROM ${ClockFixStore.TABLE} c WHERE c.workout_id = w.id) AS time_unknown FROM workout w"
    }
}

private fun ContentValues.putOrNull(key: String, value: Int?) {
    if (value == null) putNull(key) else put(key, value)
}

private fun Cursor.intOrNull(column: String): Int? {
    val i = getColumnIndexOrThrow(column)
    return if (isNull(i)) null else getInt(i)
}
