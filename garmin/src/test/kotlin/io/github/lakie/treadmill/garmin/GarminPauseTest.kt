package io.github.lakie.treadmill.garmin

import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** «Надсилати автоматично» вимкнено: черга на паузі (docs/dev/garmin.md). */
class GarminPauseTest {
    private val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val db = TestDb(conn)
    private val store = GarminOutboxStore(db).also {
        db.exec("PRAGMA foreign_keys = ON")
        db.exec("CREATE TABLE workout (id INTEGER PRIMARY KEY)")
        (1L..6L).forEach { id -> db.exec("INSERT INTO workout (id) VALUES (?)", listOf(id)) }
        it.ensureTable()
    }
    private val uploaded = ArrayList<Long>()
    private fun runner(now: Long = 1_000) = OutboxRunner(store, { uploaded += it.workoutId; UploadResult.Uploaded("u") }, clock = { now })

    @AfterTest
    fun close() = conn.close()

    @Test
    fun `paused items are queued but the runner does not send them`() {
        store.enqueue(1, 10, 0, paused = true)
        store.enqueue(2, 20, 0)
        assertEquals(OutboxState.PAUSED, store.get(1)?.state)
        assertEquals(1, store.pausedCount(10))
        assertEquals(listOf(2L), store.due(1_000).map { it.workoutId })
        runner().run()
        assertEquals(listOf(2L), uploaded)
        assertEquals(OutboxState.PAUSED, store.get(1)?.state)
        assertNull(store.nextAttemptAt(), "таймер не будиться заради паузи")
    }

    @Test
    fun `manual send works while paused`() {
        store.enqueue(1, 10, 0, paused = true)
        store.resend(1, 10, 500)
        runner().run()
        assertEquals(listOf(1L), uploaded)
        assertEquals(OutboxState.SENT, store.get(1)?.state)
    }

    @Test
    fun `pausing a profile parks pending items without problems, others untouched`() {
        store.enqueue(1, 10, 0)
        store.update(store.get(1)!!.copy(failures = 6, problem = OutboxProblem.REPEATED_FAILURES))
        store.enqueue(2, 10, 0)
        store.update(store.get(2)!!.copy(state = OutboxState.REJECTED, problem = OutboxProblem.REJECTED))
        store.enqueue(3, 20, 0)
        assertEquals(1, store.pauseProfile(10))
        assertEquals(OutboxState.PAUSED, store.get(1)?.state)
        assertEquals(OutboxState.REJECTED, store.get(2)?.state)
        assertEquals(OutboxState.PENDING, store.get(3)?.state)
        assertEquals(setOf(OutboxProblem.REJECTED), store.problems()[10], "на паузі — без проблеми «зламаний сінк»")
        store.markStuck(OutboxPolicy.STUCK_AFTER_MS * 2)
        assertNull(store.get(1)?.problem, "на паузі не «застрягає»")
    }

    @Test
    fun `resume - yes sends the queue now`() {
        store.enqueue(1, 10, 0, paused = true)
        store.enqueue(2, 10, 0, paused = true)
        store.enqueue(3, 20, 0, paused = true)
        assertEquals(2, store.resumePaused(10, 900))
        runner().run()
        assertEquals(listOf(1L, 2L), uploaded.sorted())
        assertEquals(OutboxState.PAUSED, store.get(3)?.state, "інший профіль лишається на паузі")
    }

    @Test
    fun `resume - only new drops the paused items, they can still be sent by hand`() {
        store.enqueue(1, 10, 0, paused = true)
        store.enqueue(2, 10, 0)
        store.update(store.get(2)!!.copy(state = OutboxState.SENT, sentAt = 1))
        assertEquals(1, store.dropPaused(10))
        assertNull(store.get(1))
        assertEquals(OutboxState.SENT, store.get(2)?.state)
        assertTrue(store.enqueue(1, 10, 2_000), "нове автонадсилання чи ручне — знову в чергу")
    }

    @Test
    fun `retry failed does not touch paused items, unlink removes them`() {
        store.enqueue(1, 10, 0, paused = true)
        store.enqueue(2, 10, 0)
        store.update(store.get(2)!!.copy(state = OutboxState.REJECTED))
        assertEquals(1, store.retryFailed(10, 100))
        assertEquals(OutboxState.PAUSED, store.get(1)?.state)
        store.unlinked(10)
        assertNull(store.get(1))
    }
}
