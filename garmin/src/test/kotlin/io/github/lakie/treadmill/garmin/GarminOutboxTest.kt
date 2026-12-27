package io.github.lakie.treadmill.garmin

import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class TestDb(val c: Connection) : SqlDb {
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
                override fun isNull(column: Int) = rs.getObject(column + 1) == null
                override fun long(column: Int) = rs.getLong(column + 1)
                override fun string(column: Int): String? = rs.getString(column + 1)
            }
            buildList { while (rs.next()) add(row(r)) }
        }
    }
}

class GarminOutboxTest {
    private val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val db = TestDb(conn)
    private val store = GarminOutboxStore(db).also {
        db.exec("PRAGMA foreign_keys = ON")
        db.exec("CREATE TABLE workout (id INTEGER PRIMARY KEY)")
        listOf(1L, 2L, 3L).forEach { id -> db.exec("INSERT INTO workout (id) VALUES (?)", listOf(id)) }
        it.ensureTable()
        it.ensureTable()
    }

    @AfterTest
    fun close() = conn.close()

    @Test
    fun enqueueIsIdempotentAndSurvivesReopen() {
        assertTrue(store.enqueue(1, 10, 100))
        assertFalse(store.enqueue(1, 10, 200))
        val again = GarminOutboxStore(db)
        assertEquals(listOf(1L), again.due(100).map { it.workoutId })
        assertEquals(100L, again.nextAttemptAt())
        assertTrue(again.due(99).isEmpty())
    }

    @Test
    fun transientFailuresBackOffThenBecomeProblem() {
        store.enqueue(1, 10, 0)
        var item = store.get(1)!!
        var now = 0L
        repeat(OutboxPolicy.MAX_FAILURES - 1) {
            item = OutboxPolicy.apply(item, UploadResult.Transient("мережа"), now)
            assertNull(item.problem, "тимчасові збої — без сповіщення")
            assertTrue(item.nextAttemptAt > now)
            now += 1000
        }
        item = OutboxPolicy.apply(item, UploadResult.Transient("мережа"), now)
        assertEquals(OutboxProblem.REPEATED_FAILURES, item.problem)
        assertEquals(OutboxState.PENDING, item.state, "і далі повторюємо")
        store.update(item)
        assertEquals(mapOf(10L to setOf(OutboxProblem.REPEATED_FAILURES)), store.problems())

        item = OutboxPolicy.apply(item, UploadResult.Uploaded("9"), now)
        store.update(item)
        assertEquals(OutboxState.SENT, store.get(1)!!.state)
        assertEquals("9", store.get(1)!!.remoteId)
        assertTrue(store.problems().isEmpty())
    }

    @Test
    fun stuckForADay() {
        store.enqueue(1, 10, 0)
        val item = OutboxPolicy.apply(store.get(1)!!, UploadResult.Transient("HTTP 503"), OutboxPolicy.STUCK_AFTER_MS)
        assertEquals(OutboxProblem.STUCK, item.problem)
    }

    @Test
    fun stuckWithoutAttempts() {
        store.enqueue(1, 10, 0)
        store.enqueue(2, 10, 1000)
        store.markStuck(OutboxPolicy.STUCK_AFTER_MS)
        assertEquals(OutboxProblem.STUCK, store.get(1)!!.problem)
        assertNull(store.get(2)!!.problem)
    }

    @Test
    fun backoffDoublesAndCaps() {
        assertEquals(60_000L, OutboxPolicy.backoff(1))
        assertEquals(120_000L, OutboxPolicy.backoff(2))
        assertEquals(6 * 3_600_000L, OutboxPolicy.backoff(50))
    }

    @Test
    fun relinkFlow() {
        store.enqueue(1, 10, 0)
        store.enqueue(2, 10, 0)
        store.enqueue(3, 20, 0)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.NeedsRelink, 5))
        store.update(OutboxPolicy.apply(store.get(2)!!, UploadResult.NeedsRelink, 5))
        assertEquals(setOf(OutboxProblem.RELINK), store.problems()[10])
        assertEquals(listOf(3L), store.due(10).map { it.workoutId })
        store.relinked(10, 50)
        assertEquals(listOf(1L, 2L, 3L), store.due(50).map { it.workoutId }.sorted())
        assertTrue(store.problems().isEmpty())
    }

    @Test
    fun relinkKeepsRejectedRetryFailedTakesAll() {
        store.enqueue(1, 10, 0)
        store.enqueue(2, 10, 0)
        store.enqueue(3, 10, 0)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Rejected("HTTP 400"), 1))
        store.update(OutboxPolicy.apply(store.get(2)!!, UploadResult.Unexpected("HTTP 403"), 1))
        store.update(OutboxPolicy.apply(store.get(3)!!, UploadResult.Uploaded("1"), 1))
        store.relinked(10, 10)
        assertEquals(OutboxState.REJECTED, store.get(1)!!.state)
        assertEquals(10L, store.get(2)!!.nextAttemptAt)
        assertNull(store.get(2)!!.problem)
        assertEquals(1, store.retryFailed(10, 20).let { store.due(20).count { it.workoutId == 1L } })
        assertEquals(OutboxState.SENT, store.get(3)!!.state)
    }

    @Test
    fun runnerSkipsRelinkProfileAndStopsOnTransient() {
        listOf(1L, 2L, 3L).forEach { store.enqueue(it, if (it == 3L) 20 else 10, 0) }
        val calls = ArrayList<Long>()
        OutboxRunner(store, { calls += it.workoutId; if (it.profileId == 10L) UploadResult.NeedsRelink else UploadResult.Transient("мережа") }, { 0 }).run()
        assertEquals(listOf(1L, 3L), calls)
        assertEquals(OutboxState.NEEDS_RELINK, store.get(2)!!.state)
        OutboxRunner(store, { throw IllegalStateException() }, { 1_000_000 }).run()
        assertEquals(OutboxProblem.UNEXPECTED, store.get(3)!!.problem)
    }

    @Test
    fun profilePauseGrowsWhicheverItemIsTried() {
        (1L..2L).forEach { store.enqueue(it, 10, 0) }
        store.enqueue(3, 20, 0)
        var now = 0L
        val pauses = ArrayList<Long>()
        repeat(4) {
            OutboxRunner(store, { if (it.profileId == 10L) UploadResult.Unexpected("HTTP 403") else UploadResult.Uploaded("x") }, { now }).run()
            val next = (1L..2L).minOf { store.get(it)!!.nextAttemptAt }
            pauses += next - now
            assertTrue((1L..2L).all { store.get(it)!!.nextAttemptAt >= next }, "пауза на весь профіль")
            now = next
        }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L), pauses)
        assertEquals(OutboxState.SENT, store.get(3)!!.state, "інший профіль не чекає")
    }

    @Test
    fun unexpectedProblemSurvivesTransientClearedBySuccess() {
        store.enqueue(1, 10, 0)
        var item = OutboxPolicy.apply(store.get(1)!!, UploadResult.Unexpected("HTTP 403"), 1)
        item = OutboxPolicy.apply(item, UploadResult.Transient("мережа"), 2)
        assertEquals(OutboxProblem.UNEXPECTED, item.problem)
        item = OutboxPolicy.apply(item, UploadResult.Uploaded("1"), 3)
        assertNull(item.problem)
    }

    @Test
    fun holdKeepsOldItemsWaitingWithoutProblem() {
        store.enqueue(1, 10, 0)
        store.enqueue(2, 10, 0)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.NeedsRelink, 1))
        store.hold(10)
        assertTrue(store.due(100).isEmpty(), "нічого не йде автоматично")
        assertTrue(store.problems().isEmpty())
        assertEquals(GarminOutboxStore.HELD_ERROR, store.get(2)!!.error)
        store.relinked(10, 200)
        assertEquals(2, store.due(200).size, "наступний вхід з тим самим id — у роботу")
    }

    @Test
    fun unexpectedAndRejected() {
        store.enqueue(1, 10, 0)
        store.enqueue(2, 10, 0)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Unexpected("формат"), 1))
        store.update(OutboxPolicy.apply(store.get(2)!!, UploadResult.Rejected("HTTP 400"), 1))
        assertEquals(setOf(OutboxProblem.UNEXPECTED, OutboxProblem.REJECTED), store.problems()[10])
        assertEquals(OutboxState.REJECTED, store.get(2)!!.state)
        store.resend(2, 10, 100)
        assertEquals(OutboxState.PENDING, store.get(2)!!.state)
        assertEquals(setOf(OutboxProblem.UNEXPECTED), store.problems()[10])
    }

    @Test
    fun unlinkKeepsSentMarksAndCascadeOnWorkoutDelete() {
        store.enqueue(1, 10, 0)
        store.enqueue(2, 10, 0)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Duplicate, 1))
        store.unlinked(10)
        assertEquals(OutboxState.SENT, store.get(1)!!.state)
        assertNull(store.get(2))
        db.exec("DELETE FROM workout WHERE id = 1")
        assertNull(store.get(1))
    }
}
