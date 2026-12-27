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
import io.github.lakie.treadmill.console.SampleCodec
import io.github.lakie.treadmill.console.WorkoutSummary

/**
 * Локальна БД консолі (ADR 0001, Р8): профілі й історія тренувань. Звичайний SQLiteOpenHelper
 * замість Room — див. docs/dev/ui.md («Чому не Room»). Схема та сама, що планувалась для Room,
 * тож перехід — без міграції даних. Живе в головному процесі консолі.
 */
internal class ConsoleDb(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE profile (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                color INTEGER NOT NULL DEFAULT 0,
                weight_kg INTEGER, age INTEGER, max_hr INTEGER,
                max_speed_tenths INTEGER, max_incline INTEGER,
                pin TEXT
            )""",
        )
        db.execSQL(
            """CREATE TABLE workout (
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
            )""",
        )
        db.execSQL("CREATE INDEX workout_profile ON workout(profile_id, started_at)")
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Версія 1 — перша; міграції додаватимуться сюди покроково, дані не видаляємо.
    }

    companion object {
        const val NAME = "console.db"
        const val VERSION = 1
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

internal class SqlHistoryStore(private val db: ConsoleDb) : HistoryStore {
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
        return db.writableDatabase.insertOrThrow("workout", null, v)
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
        db.writableDatabase.delete("workout", "id = ?", arrayOf(id.toString()))
    }

    private fun Cursor.entry(withSamples: Boolean) = HistoryEntry(
        id = getLong(getColumnIndexOrThrow("id")),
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
            samples = if (withSamples) SampleCodec.decode(getString(getColumnIndexOrThrow("samples"))) else emptyList(),
            endedByKey = getInt(getColumnIndexOrThrow("ended_by_key")) != 0,
        ),
    )
}

private fun ContentValues.putOrNull(key: String, value: Int?) {
    if (value == null) putNull(key) else put(key, value)
}

private fun Cursor.intOrNull(column: String): Int? {
    val i = getColumnIndexOrThrow(column)
    return if (isNull(i)) null else getInt(i)
}
