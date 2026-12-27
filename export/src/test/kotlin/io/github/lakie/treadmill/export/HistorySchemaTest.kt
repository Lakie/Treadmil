package io.github.lakie.treadmill.export

import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Справжній SQLite (sqlite-jdbc) замість Android: та сама схема й SQL, що в `ConsoleDb`. */
internal class JdbcDb(val connection: Connection) : SqlDb {
    override fun exec(sql: String, args: List<Any?>) {
        connection.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.execute()
        }
    }

    override fun <T> query(sql: String, args: List<String>, row: (SqlRow) -> T): List<T> =
        connection.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setString(i + 1, a) }
            st.executeQuery().use { rs ->
                val r = object : SqlRow {
                    override fun isNull(column: Int): Boolean = rs.getObject(column + 1) == null
                    override fun long(column: Int): Long = rs.getLong(column + 1)
                    override fun string(column: Int): String? = rs.getString(column + 1)
                }
                buildList { while (rs.next()) add(row(r)) }
            }
        }

    /** Усі колонки результату текстом. */
    fun rows(sql: String, args: List<String>): List<List<String?>> = connection.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setString(i + 1, a) }
        st.executeQuery().use { rs ->
            val n = rs.metaData.columnCount
            buildList { while (rs.next()) add((1..n).map { rs.getString(it) }) }
        }
    }

    fun columns(table: String): List<String> = query("PRAGMA table_info($table)") { it.string(1)!! }

    companion object {
        fun memory(): JdbcDb = JdbcDb(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
    }
}

class HistorySchemaTest {
    private val db = JdbcDb.memory()

    @AfterTest
    fun close() = db.connection.close()

    /** Схема v1 — дослівно з `ConsoleDb.onCreate` етапу 3. */
    private fun createV1() {
        db.exec(
            """CREATE TABLE profile (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                color INTEGER NOT NULL DEFAULT 0,
                weight_kg INTEGER, age INTEGER, max_hr INTEGER,
                max_speed_tenths INTEGER, max_incline INTEGER,
                pin TEXT
            )""",
        )
        db.exec(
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
        db.exec("CREATE INDEX workout_profile ON workout(profile_id, started_at)")
    }

    private fun insertV1Workout(profile: Long, startedAt: Long, samples: String): Long {
        db.exec(
            "INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, avg_hr, max_hr, elevation_m, zones, ended_by_key, samples) " +
                "VALUES (?, ?, 600, 1000, 50, 60, 120, 150, 3, '0,1,2,3,4', 0, ?)",
            listOf(profile, startedAt, samples),
        )
        return db.query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    @Test
    fun migration1to2KeepsEveryRowAndMovesSamples() {
        createV1()
        db.exec("INSERT INTO profile (name, weight_kg) VALUES ('Аня', 60)")
        val w1 = insertV1Workout(1, 1000, "0:50:0:0;1:52:1:120;2:55:1:121")
        val w2 = insertV1Workout(1, 2000, "")
        val w3 = insertV1Workout(1, 3000, "0:50:0:0;зламано;1:50:0:0;1:60:0:0") // пошкоджена частина й повтор секунди
        val before = db.query("SELECT * FROM workout ORDER BY id") { r -> (0 until 13).map { r.string(it) } }

        HistorySchema.migrate(db, 1, 2)

        assertEquals(before, db.query("SELECT * FROM workout ORDER BY id") { r -> (0 until 13).map { r.string(it) } }, "workout незмінний (і samples теж — для коду v1)")
        assertEquals(listOf("Аня"), db.query("SELECT name FROM profile") { it.string(0) })
        val s1 = db.query(HistorySchema.SELECT_SAMPLES, listOf(w1.toString())) { r -> listOf(r.long(0), r.long(1), r.long(2), r.long(3)) to r.isNull(4) }
        assertEquals(listOf(listOf(0L, 50L, 0L, 0L), listOf(1L, 52L, 1L, 120L), listOf(2L, 55L, 1L, 121L)), s1.map { it.first })
        assertTrue(s1.all { it.second }, "дистанція записів v1 невідома (NULL)")
        assertEquals(0, db.query(HistorySchema.SELECT_SAMPLES, listOf(w2.toString())) { 1 }.size)
        assertEquals(2, db.query(HistorySchema.SELECT_SAMPLES, listOf(w3.toString())) { 1 }.size)
    }

    @Test
    fun freshSchemaEqualsMigratedSchema() {
        createV1()
        HistorySchema.migrate(db, 1, HistorySchema.VERSION)
        val migrated = listOf("profile", "workout", "workout_sample").associateWith { db.columns(it) }
        val fresh = JdbcDb.memory()
        try {
            HistorySchema.create(fresh)
            assertEquals(migrated, listOf("profile", "workout", "workout_sample").associateWith { fresh.columns(it) })
        } finally {
            fresh.connection.close()
        }
    }

    @Test
    fun deletingWorkoutOrProfileDeletesSamples() {
        HistorySchema.create(db)
        db.exec("INSERT INTO profile (name) VALUES ('A')")
        val w = insertV1Workout(1, 1, "")
        db.exec(HistorySchema.INSERT_SAMPLE, listOf(w, 0, 50, 0, 0, 0))
        db.exec(HistorySchema.INSERT_SAMPLE, listOf(w, 0, 99, 0, 0, 0)) // повтор секунди ігнорується
        db.exec(HistorySchema.INSERT_SAMPLE, listOf(w, 1, 50, 0, 0, 1))
        assertEquals(2, db.query("SELECT count(*) FROM workout_sample") { it.long(0) }.single().toInt())
        db.exec("DELETE FROM profile")
        assertEquals(0, db.query("SELECT count(*) FROM workout_sample") { it.long(0) }.single().toInt())
    }

    @Test
    fun unsupportedMigrationsAreRejected() {
        assertFailsWith<IllegalArgumentException> { HistorySchema.migrate(db, 0, 2) }
        assertFailsWith<IllegalArgumentException> { HistorySchema.migrate(db, 2, 1) }
        assertFailsWith<IllegalArgumentException> { HistorySchema.migrate(db, 1, HistorySchema.VERSION + 1) }
    }

    @Test
    fun legacyCodecRoundTrip() {
        val s = listOf(ExportSample(0, 50, 1, 0, 7), ExportSample(1, 51, 2, 130, 8))
        assertEquals(s.map { it.copy(distanceMeters = null) }, LegacySamples.decode(LegacySamples.encode(s)))
        assertEquals(emptyList(), LegacySamples.decode(""))
    }
}
