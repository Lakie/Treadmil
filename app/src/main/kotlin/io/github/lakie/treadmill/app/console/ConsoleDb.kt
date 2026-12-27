package io.github.lakie.treadmill.app.console

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.lakie.treadmill.console.HistoryEntry
import io.github.lakie.treadmill.console.HistoryStore
import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.ProfileStore
import io.github.lakie.treadmill.console.Sample
import io.github.lakie.treadmill.console.SampleCodec
import io.github.lakie.treadmill.console.WorkoutSummary
import io.github.lakie.treadmill.export.HistorySchema
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow

/**
 * Локальна БД консолі (ADR 0001, Р8): профілі, історія тренувань, семпли 1 Гц. Звичайний
 * SQLiteOpenHelper замість Room — див. docs/dev/ui.md («Чому не Room»). Схема й міграції — у
 * `:export` ([HistorySchema], з тестами на JVM). Одна на процес: її ділять консоль і [HistoryProvider].
 */
internal class ConsoleDb private constructor(context: Context) : SQLiteOpenHelper(context, NAME, null, HistorySchema.VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        HistorySchema.create(AndroidSqlDb(db))
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Уже в транзакції SQLiteOpenHelper: помилка відкочує всю міграцію, дані лишаються у v1.
        HistorySchema.migrate(AndroidSqlDb(db), oldVersion, newVersion)
    }

    companion object {
        const val NAME = "console.db"

        @Volatile
        private var instance: ConsoleDb? = null

        @Synchronized
        fun get(context: Context): ConsoleDb = instance ?: ConsoleDb(context.applicationContext).also { instance = it }
    }
}

/** [SqlDb] поверх Android SQLite — для схеми й міграцій з `:export`. */
internal class AndroidSqlDb(private val db: SQLiteDatabase) : SqlDb {
    override fun exec(sql: String, args: List<Any?>) {
        if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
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
 * форматі v1, щоб базу v2 міг прочитати код попередньої версії (відкат OTA, Р7).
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
            w.setTransactionSuccessful()
            id
        } finally {
            w.endTransaction()
        }
        onChange()
        return id
    }

    override fun list(profileId: Long): List<HistoryEntry> =
        db.readableDatabase.query("workout", null, "profile_id = ?", arrayOf(profileId.toString()), null, null, "started_at DESC", "200").use { c ->
            buildList { while (c.moveToNext()) add(c.entry(withSamples = false)) }
        }

    override fun get(id: Long): HistoryEntry? =
        db.readableDatabase.query("workout", null, "id = ?", arrayOf(id.toString()), null, null, null).use { c ->
            if (c.moveToFirst()) c.entry(withSamples = true) else null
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
            ),
        )
    }
}

private fun ContentValues.putOrNull(key: String, value: Int?) {
    if (value == null) putNull(key) else put(key, value)
}

private fun Cursor.intOrNull(column: String): Int? {
    val i = getColumnIndexOrThrow(column)
    return if (isNull(i)) null else getInt(i)
}
