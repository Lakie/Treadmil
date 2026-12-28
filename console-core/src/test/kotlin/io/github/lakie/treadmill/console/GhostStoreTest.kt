package io.github.lakie.treadmill.console

import io.github.lakie.treadmill.console.ghost.GhostStore
import io.github.lakie.treadmill.console.ghost.WorkoutGhostMeta
import io.github.lakie.treadmill.export.HistorySchema
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class GhostJdbc(val c: Connection) : SqlDb {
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

class GhostStoreTest {
    private val db = GhostJdbc(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
    private val store = GhostStore(db)

    init {
        HistorySchema.create(db)
        store.ensureTable()
        store.ensureTable() // ідемпотентно
        db.exec("INSERT INTO profile (name) VALUES ('Аня')")
    }

    @AfterTest
    fun close() = db.c.close()

    private fun workout(startedAt: Long): Long {
        db.exec(
            "INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, elevation_m, zones, samples) VALUES (1, ?, 600, 1000, 50, 60, 0, '0,0,0,0,0', '')",
            listOf(startedAt),
        )
        return db.query("SELECT max(id) FROM workout") { it.long(0) }.single()
    }

    @Test
    fun `meta is saved, read back, keyed by program and deleted with the workout`() {
        val a = workout(1_000)
        val b = workout(2_000)
        store.save(WorkoutGhostMeta(a, "intervals"))
        store.save(WorkoutGhostMeta(b, "intervals", ghostWorkoutId = a, ghostStartedAtMillis = 1_000, deltaSeconds = 72, deltaMeters = 210))
        assertEquals(WorkoutGhostMeta(b, "intervals", a, 1_000, 72, 210), store.get(b))
        assertEquals(mapOf(a to "intervals", b to "intervals"), store.programIds(1))
        db.exec("DELETE FROM workout WHERE id = ?", listOf(a))
        assertNull(store.get(a))
        assertEquals(1_000L, store.get(b)?.ghostStartedAtMillis, "позначка лишається й без привида")
    }
}
