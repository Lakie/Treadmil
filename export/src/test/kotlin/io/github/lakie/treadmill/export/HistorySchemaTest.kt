package io.github.lakie.treadmill.export

import java.sql.Connection
import java.nio.file.Files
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

    override fun execBatch(sql: String, rows: List<List<Any?>>) {
        connection.prepareStatement(sql).use { st ->
            for (row in rows) {
                row.forEachIndexed { i, a -> st.setObject(i + 1, a) }
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    override fun <T> inTransaction(block: () -> T): T {
        val auto = connection.autoCommit
        if (!auto) return block() // уже в транзакції (емуляція onCreate/onUpgrade)
        connection.autoCommit = false
        try {
            return block().also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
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

    var userVersion: Int
        get() = query("PRAGMA user_version") { it.long(0).toInt() }.single()
        set(v) = exec("PRAGMA user_version = $v")

    companion object {
        fun memory(): JdbcDb = open("jdbc:sqlite::memory:")

        fun open(url: String): JdbcDb = JdbcDb(DriverManager.getConnection(url)).also { it.exec("PRAGMA foreign_keys = ON") }
    }
}

/**
 * Логіка `SQLiteOpenHelper.getWritableDatabase` (AOSP): 0 → onCreate; менша → onUpgrade; більша →
 * onDowngrade (за замовчуванням — виняток «Can't downgrade»); потім версія = [version]; далі onOpen.
 */
internal class OpenHelper(
    private val version: Int,
    private val onCreate: (JdbcDb) -> Unit,
    private val onUpgrade: (JdbcDb, Int, Int) -> Unit = { _, _, _ -> },
    private val onDowngrade: (JdbcDb, Int, Int) -> Unit = { _, old, new -> throw IllegalStateException("Can't downgrade database from version $old to $new") },
    private val onOpen: (JdbcDb) -> Unit = {},
) {
    fun open(db: JdbcDb) {
        val current = db.userVersion
        if (current != version) {
            db.inTransaction {
                when {
                    current == 0 -> onCreate(db)
                    current > version -> onDowngrade(db, current, version)
                    else -> onUpgrade(db, current, version)
                }
                db.userVersion = version
            }
        }
        onOpen(db)
    }
}

class HistorySchemaTest {
    private val file = Files.createTempFile("console", ".db")
    private fun connect() = JdbcDb.open("jdbc:sqlite:$file")

    @AfterTest
    fun cleanup() {
        Files.deleteIfExists(file)
    }

    /** Схема v1 — дослівно з `ConsoleDb.onCreate` етапу 3. */
    private fun createV1(db: JdbcDb) {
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

    /** Збірка етапу 3: версія 1, без onDowngrade (виняток), без onOpen. */
    private val oldBuild = OpenHelper(1, ::createV1)

    /** Поточна збірка — як `ConsoleDb`. */
    private val newBuild = OpenHelper(HistorySchema.VERSION, HistorySchema::create, onDowngrade = { _, _, _ -> }, onOpen = { HistorySchema.ensureSamples(it) })

    private fun insertWorkout(db: JdbcDb, startedAt: Long, samples: String): Long {
        db.exec(
            "INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, avg_hr, max_hr, elevation_m, zones, ended_by_key, samples) " +
                "VALUES (1, ?, 600, 1000, 50, 60, 120, 150, 3, '0,1,2,3,4', 0, ?)",
            listOf(startedAt, samples),
        )
        return db.query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    private fun samples(db: JdbcDb, workout: Long) =
        db.query(HistorySchema.SELECT_SAMPLES, listOf(workout.toString())) { r -> listOf(r.long(0), r.long(1), r.long(2), r.long(3)) to r.isNull(4) }

    private fun workouts(db: JdbcDb) = db.rows("SELECT * FROM workout ORDER BY id", emptyList())

    private fun count(db: JdbcDb, table: String) = db.query("SELECT count(*) FROM $table") { it.long(0).toInt() }.single()

    @Test
    fun oldBaseNewBuildThenOldBuildAgain() {
        var w1 = 0L
        var w3 = 0L
        var before = emptyList<List<String?>>()
        connect().use { db ->
            oldBuild.open(db)
            db.exec("INSERT INTO profile (name, weight_kg) VALUES ('Аня', 60)")
            w1 = insertWorkout(db, 1000, "0:50:0:0;1:52:1:120;2:55:1:121")
            insertWorkout(db, 2000, "")
            w3 = insertWorkout(db, 3000, "0:50:0:0;зламано;1:50:0:0;1:60:0:0") // пошкоджена частина й повтор секунди
            before = workouts(db)
        }
        connect().use { db ->
            newBuild.open(db)
            assertEquals(1, db.userVersion, "версія не змінилась")
            assertEquals(before, workouts(db), "workout незмінний (і samples теж — для старої збірки)")
            assertEquals(listOf("Аня"), db.query("SELECT name FROM profile") { it.string(0) })
            val s1 = samples(db, w1)
            assertEquals(listOf(listOf(0L, 50L, 0L, 0L), listOf(1L, 52L, 1L, 120L), listOf(2L, 55L, 1L, 121L)), s1.map { it.first })
            assertTrue(s1.all { it.second }, "дистанція старих записів невідома (NULL)")
            assertEquals(2, samples(db, w3).size)
        }
        // Відкат OTA: стара збірка відкриває базу без винятку і пише своє тренування.
        var w4 = 0L
        connect().use { db ->
            oldBuild.open(db)
            assertEquals(1, db.userVersion)
            w4 = insertWorkout(db, 4000, "0:40:0:0;1:41:0:0")
            db.exec("DELETE FROM workout WHERE id = ?", listOf(w1)) // каскад і в старій збірці
        }
        connect().use { db ->
            newBuild.open(db)
            assertEquals(0, samples(db, w1).size)
            assertEquals(2, samples(db, w4).size, "тренування старої збірки перенесено")
            val total = count(db, "workout_sample")
            newBuild.open(db)
            assertEquals(total, count(db, "workout_sample"), "повторне відкриття нічого не дублює")
            assertEquals(0, HistorySchema.ensureSamples(db))
        }
    }

    @Test
    fun devBaseAtVersion2GoesBackTo1AndOpensInOldBuild() {
        connect().use { db ->
            newBuild.open(db)
            db.exec("INSERT INTO profile (name) VALUES ('A')")
            insertWorkout(db, 1, "0:50:0:0")
            db.userVersion = 2 // dev-збірка етапу 5 до цього рішення
        }
        connect().use { db ->
            newBuild.open(db)
            assertEquals(1, db.userVersion)
            assertEquals(1, count(db, "workout_sample"))
        }
        connect().use { db ->
            oldBuild.open(db) // не кидає «Can't downgrade»
            assertEquals(1, count(db, "workout"))
        }
    }

    @Test
    fun freshSchemaEqualsUpgradedOldSchema() {
        val tables = listOf("profile", "workout", "workout_sample")
        val upgraded = connect().use { db ->
            oldBuild.open(db)
            newBuild.open(db)
            tables.associateWith { db.columns(it) }
        }
        JdbcDb.memory().use { fresh ->
            newBuild.open(fresh)
            assertEquals(upgraded, tables.associateWith { fresh.columns(it) })
            assertEquals(1, fresh.userVersion)
        }
    }

    @Test
    fun deletingWorkoutOrProfileDeletesSamples() {
        JdbcDb.memory().use { db ->
            newBuild.open(db)
            db.exec("INSERT INTO profile (name) VALUES ('A')")
            val w = insertWorkout(db, 1, "")
            db.execBatch(HistorySchema.INSERT_SAMPLE, listOf(listOf(w, 0, 50, 0, 0, 0), listOf(w, 0, 99, 0, 0, 0), listOf(w, 1, 50, 0, 0, 1)))
            assertEquals(2, count(db, "workout_sample"), "повтор секунди ігнорується")
            db.exec("DELETE FROM profile")
            assertEquals(0, count(db, "workout_sample"))
        }
    }

    @Test
    fun foreignSampleTableFailsWithoutTouchingWorkouts() {
        JdbcDb.memory().use { db ->
            oldBuild.open(db)
            db.exec("INSERT INTO profile (name) VALUES ('A')")
            insertWorkout(db, 1, "0:50:0:0")
            db.exec("CREATE TABLE workout_sample (x INTEGER)") // чужа таблиця з тим самим ім'ям
            assertFailsWith<Exception> { HistorySchema.ensureSamples(db) }
            assertEquals(1, count(db, "workout"))
        }
    }

    @Test
    fun legacyCodecRoundTrip() {
        val s = listOf(ExportSample(0, 50, 1, 0, 7), ExportSample(1, 51, 2, 130, 8))
        assertEquals(s.map { it.copy(distanceMeters = null) }, LegacySamples.decode(LegacySamples.encode(s)))
        assertEquals(emptyList(), LegacySamples.decode(""))
    }
}

private inline fun <T> JdbcDb.use(block: (JdbcDb) -> T): T = try {
    block(this)
} finally {
    connection.close()
}
