package io.github.lakie.treadmill.console

import io.github.lakie.treadmill.export.HistorySchema
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class ClockJdbc(val c: Connection) : SqlDb {
    override fun exec(sql: String, args: List<Any?>) {
        c.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.execute()
        }
    }

    override fun execBatch(sql: String, rows: List<List<Any?>>) = rows.forEach { exec(sql, it) }

    override fun <T> inTransaction(block: () -> T): T = block()

    override fun <T> query(sql: String, args: List<String>, row: (SqlRow) -> T): List<T> = c.prepareStatement(sql).use { st ->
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
}

class ClockFixStoreTest {
    private val db = ClockJdbc(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
    private val store = ClockFixStore(db)
    private val r804Boot = 1_293_890_400_000L
    private val dec2026 = 1_798_000_000_000L

    init {
        HistorySchema.create(db)
        store.ensureTable()
        store.ensureTable()
        db.exec("INSERT INTO profile (name) VALUES ('Аня')")
    }

    @AfterTest
    fun close() = db.c.close()

    private fun workout(startedAt: Long, duration: Int = 600): Long {
        db.exec(
            "INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, elevation_m, zones, samples) VALUES (1, ?, ?, 1000, 50, 60, 0, '0,0,0,0,0', '')",
            listOf(startedAt, duration),
        )
        return db.query("SELECT max(id) FROM workout") { it.long(0) }.single()
    }

    private fun startedAt(id: Long) = db.query("SELECT started_at FROM workout WHERE id = ?", listOf(id.toString())) { it.long(0) }.single()

    @Test
    fun `same boot - start is recomputed from monotonic time, marker removed`() {
        val id = workout(r804Boot)
        store.markUnknown(id, startedMonoMillis = 60_000, bootId = "b1")
        assertTrue(store.isUnknown(id))
        // Wi-Fi через 20 хв після початку: годинник став валідним.
        val fixed = store.fix(nowWall = dec2026, nowMono = 60_000 + 20 * 60_000, bootId = "b1")
        assertEquals(listOf(FixedWorkout(id, 1, dec2026 - 20 * 60_000)), fixed)
        assertEquals(dec2026 - 20 * 60_000, startedAt(id))
        assertFalse(store.isUnknown(id))
        assertEquals(emptyList(), store.fix(dec2026, 2_000_000, "b1"), "вдруге — нічого")
    }

    @Test
    fun `another boot - time stays unknown, record kept`() {
        val id = workout(r804Boot)
        store.markUnknown(id, 60_000, "b1")
        assertEquals(emptyList(), store.fix(dec2026, 5_000_000, "b2"))
        assertTrue(store.isUnknown(id))
        assertEquals(r804Boot, startedAt(id))
    }

    @Test
    fun `without boot id - only if the monotonic clock could not have been reset`() {
        val id = workout(r804Boot, duration = 600)
        store.markUnknown(id, 60_000, null)
        assertEquals(emptyList(), store.fix(dec2026, 60_000 + 599_000, null), "монотонний час менший за кінець тренування — було перезавантаження")
        assertEquals(1, store.fix(dec2026, 60_000 + 700_000, null).size)
    }

    @Test
    fun `deleting the workout deletes the marker`() {
        val id = workout(r804Boot)
        store.markUnknown(id, 1, "b1")
        db.exec("DELETE FROM workout WHERE id = ?", listOf(id))
        assertFalse(store.isUnknown(id))
    }
}
