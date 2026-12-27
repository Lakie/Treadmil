package io.github.lakie.treadmill.export

import io.github.lakie.treadmill.export.HistoryContract.Samples
import io.github.lakie.treadmill.export.HistoryContract.Workouts
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class HistoryQueriesTest {
    private val db = JdbcDb.memory()

    @BeforeTest
    fun fill() {
        HistorySchema.create(db)
        db.exec("INSERT INTO profile (name, weight_kg, age, pin) VALUES ('Аня', 60, 30, '1234')")
        db.exec("INSERT INTO profile (name) VALUES ('Богдан')")
        for ((i, p) in listOf(1, 1, 2).withIndex()) {
            db.exec(
                "INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, avg_hr, max_hr, elevation_m, zones, samples) " +
                    "VALUES (?, ?, 600, ?, 50, 60, ?, NULL, 0, '', '')",
                listOf(p, 1000L * (i + 1), 1000 * (i + 1), if (i == 0) null else 120),
            )
        }
        for (s in 0 until 5) db.exec(HistorySchema.INSERT_SAMPLE, listOf(1, s, 50 + s, 0, 0, s * 2))
    }

    @AfterTest
    fun close() = db.connection.close()

    private fun run(q: SqlQuery): List<List<String?>> = db.rows(q.sql, q.args)

    @Test
    fun defaultProjectionAndSort() {
        val rows = run(HistoryQueries.build(HistoryQueries.WORKOUTS, null, null, null, null))
        assertEquals(listOf("3", "2", "1"), rows.map { it[0] }) // новіші першими
        assertEquals(HistoryQueries.WORKOUTS.publicColumns.size, rows[0].size)
    }

    @Test
    fun selectionWithArgsProjectionSortAndLimit() {
        val q = HistoryQueries.build(
            HistoryQueries.WORKOUTS,
            arrayOf(Workouts.ID, Workouts.DISTANCE_M),
            "${Workouts.PROFILE_ID} = ? AND ${Workouts.DISTANCE_M} >= ? and ${Workouts.AVG_HEART_RATE} IS NOT NULL",
            arrayOf("1", "500"),
            "${Workouts.STARTED_AT} desc, ${Workouts.ID}",
            limit = "10",
        )
        assertEquals(listOf(listOf("2", "2000")), run(q))
    }

    @Test
    fun isNullAndAliasedColumns() {
        val q = HistoryQueries.build(HistoryQueries.WORKOUTS, arrayOf(Workouts.ID), "${Workouts.AVG_HEART_RATE} IS NULL", null, null)
        assertEquals(listOf(listOf("1")), run(q))
    }

    @Test
    fun samplesAreScopedToWorkoutFromUri() {
        val q = HistoryQueries.build(
            HistoryQueries.SAMPLES, arrayOf(Samples.SECOND, Samples.DISTANCE_M), "${Samples.SECOND} > ?", arrayOf("2"), null,
            fixed = mapOf("workout_id" to 1L),
        )
        assertEquals(listOf(listOf("3", "6"), listOf("4", "8")), run(q))
        val other = HistoryQueries.build(HistoryQueries.SAMPLES, null, null, null, null, fixed = mapOf("workout_id" to 2L))
        assertEquals(emptyList(), run(other))
    }

    @Test
    fun profilesExposeOnlyIdAndName() {
        assertEquals(listOf(HistoryContract.Profiles.ID, HistoryContract.Profiles.NAME), HistoryQueries.PROFILES.publicColumns)
        assertEquals(listOf(listOf("1", "Аня"), listOf("2", "Богдан")), run(HistoryQueries.build(HistoryQueries.PROFILES, null, null, null, null)))
        for (secret in listOf("weight_kg", "age", "pin", "max_hr")) {
            assertFailsWith<IllegalArgumentException>(secret) { HistoryQueries.build(HistoryQueries.PROFILES, arrayOf(secret), null, null, null) }
            assertFailsWith<IllegalArgumentException>(secret) { HistoryQueries.build(HistoryQueries.PROFILES, null, "$secret = ?", arrayOf("1"), null) }
            assertFailsWith<IllegalArgumentException>(secret) { HistoryQueries.build(HistoryQueries.PROFILES, null, null, null, secret) }
        }
    }

    @Test
    fun injectionAttemptsAreRejected() {
        val t = HistoryQueries.WORKOUTS
        val badProjections = listOf("*", "_id, (SELECT pin FROM profile)", "_id FROM profile --", "count(*)", "pin", "id AS x")
        for (p in badProjections) assertFailsWith<IllegalArgumentException>(p) { HistoryQueries.build(t, arrayOf(p), null, null, null) }
        val badSelections = listOf(
            "1=1",
            "_id = 1",
            "_id = ? OR 1=1",
            "_id = ?; DROP TABLE workout",
            "_id = ? AND",
            "_id = ? -- ",
            "_id = (SELECT 1)",
            "_id IN (?)",
            "_id = ? UNION SELECT pin FROM profile",
            "profile_id = ? AND (SELECT pin FROM profile) = ?",
            "_id LIKE ?",
            "_id = '?'",
        )
        for (s in badSelections) {
            assertFailsWith<IllegalArgumentException>(s) { HistoryQueries.build(t, null, s, arrayOf("1", "2").copyOf(s.count { it == '?' }).requireNoNulls(), null) }
        }
        val badSorts = listOf("_id; DROP TABLE workout", "(SELECT pin FROM profile)", "_id DESC LIMIT 1", "1", "random()", "_id COLLATE NOCASE")
        for (s in badSorts) assertFailsWith<IllegalArgumentException>(s) { HistoryQueries.build(t, null, null, null, s) }
        for (l in listOf("0", "-1", "1; DROP TABLE workout", "1,2", "100001", "99999999999")) {
            assertFailsWith<IllegalArgumentException>(l) { HistoryQueries.build(t, null, null, null, null, limit = l) }
        }
        // Кількість ? має збігатися з аргументами.
        assertFailsWith<IllegalArgumentException> { HistoryQueries.build(t, null, "_id = ?", null, null) }
        assertFailsWith<IllegalArgumentException> { HistoryQueries.build(t, null, "_id = ?", arrayOf("1", "2"), null) }
        assertFailsWith<IllegalArgumentException> { HistoryQueries.build(t, null, null, arrayOf("1"), null) }
    }

    @Test
    fun hostileArgumentsAreJustValues() {
        val q = HistoryQueries.build(HistoryQueries.WORKOUTS, arrayOf(Workouts.ID), "${Workouts.ID} = ?", arrayOf("1 OR 1=1"), null)
        assertEquals(emptyList(), run(q))
        assertEquals(3, run(HistoryQueries.build(HistoryQueries.WORKOUTS, null, null, null, null)).size, "таблиця на місці")
        assertFalse("1 OR 1=1" in q.sql)
    }
}
