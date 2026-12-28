package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.export.HistorySchema
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Справжній SQLite (sqlite-jdbc): те саме SQL, що в `ConsoleDb` на планшеті. */
internal class Jdbc(val c: Connection) : SqlDb {
    override fun exec(sql: String, args: List<Any?>) {
        c.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.execute()
        }
    }

    override fun execBatch(sql: String, rows: List<List<Any?>>) {
        for (r in rows) exec(sql, r)
    }

    override fun <T> inTransaction(block: () -> T): T {
        if (!c.autoCommit) return block()
        c.autoCommit = false
        try {
            return block().also { c.commit() }
        } catch (e: Throwable) {
            c.rollback()
            throw e
        } finally {
            c.autoCommit = true
        }
    }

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

class WorkoutLibraryStoreTest {
    private val db = Jdbc(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
    private val store = WorkoutLibraryStore(db)
    private var now = 1_000_000L
    private val library = WorkoutLibrary(store) { now }
    private val profile: Long

    init {
        HistorySchema.create(db)
        db.exec("PRAGMA user_version = 1")
        store.ensureTables()
        db.exec("INSERT INTO profile (name) VALUES ('Аня')")
        profile = db.query("SELECT id FROM profile") { it.long(0) }.single()
    }

    @AfterTest
    fun close() = db.c.close()

    private fun historyRow(): Long {
        db.exec(
            "INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, elevation_m, zones, samples) VALUES (?, 0, 60, 100, 5, 40, 0, '', '')",
            listOf(profile),
        )
        return db.query("SELECT max(id) FROM workout") { it.long(0) }.single()
    }

    @Test
    fun `tables are added idempotently and user_version stays 1 for an OTA rollback`() {
        store.ensureTables()
        store.ensureTables()
        assertEquals(1, db.query("PRAGMA user_version") { it.long(0).toInt() }.single())
        val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table'") { it.string(0)!! }.toSet()
        assertTrue(tables.containsAll(listOf("library_setting", "plan_progress", "plan_session_log", "workout_program")), tables.toString())
    }

    @Test
    fun `speeds, level and heart rate zone are stored per profile and clamped to the limits`() {
        library.setSpeed(profile, SpeedRef.W, 38, SpeedRange.of(ProfileLimits(null, null)))
        library.setSpeed(profile, SpeedRef.J, 150, SpeedRange.of(ProfileLimits(90, null)))
        library.setLevel(profile, Level.L1)
        library.setHrZone(profile, 110..130)
        val s = library.settings(profile)
        assertEquals(mapOf(SpeedRef.W to 38, SpeedRef.J to 90), s.speeds.tenths)
        assertEquals(Level.L1, s.level)
        assertEquals(110..130, s.hrZone)
        library.setLevel(profile, null)
        assertNull(library.settings(profile).level)
    }

    @Test
    fun `the guest has no stored settings or plans`() {
        library.setSpeed(Profile.GUEST_ID, SpeedRef.W, 40, SpeedRange(10, 220))
        assertEquals(LibrarySettings(), library.settings(Profile.GUEST_ID))
        assertNull(library.recordOutcome(Profile.GUEST_ID, null, RunRecord("start_12", 1, Variant.ORIGINAL, SessionStatus.COMPLETED_AS_PLANNED, "", PlanRef("plan_a", "main", 0, 0), 720)))
        assertEquals(0, db.query("SELECT count(*) FROM plan_session_log") { it.long(0) }.single())
    }

    @Test
    fun `a plan session result, the survey and the next suggestion are persisted`() {
        val plan = PlanCatalog.A
        assertEquals(PlanProgress.notStarted(plan), library.progress(profile, plan))
        val h = historyRow()
        val record = RunRecord("start_12", 1, Variant.ORIGINAL, SessionStatus.COMPLETED_AS_PLANNED, "", PlanRef("plan_a", "main", 0, 0), 720)
        val logId = assertNotNull(library.recordOutcome(profile, h, record))
        assertEquals(record, store.result(h))
        val waiting = library.progress(profile, plan)
        assertEquals(PlanReason.NEEDS_FEEDBACK, waiting.reason, "без відповіді наступне не пропонується")
        assertEquals(0 to 0, waiting.stageIndex to waiting.sessionIndex)

        val after = assertNotNull(library.answer(profile, h, logId, plan.id, Feedback.OK))
        assertEquals(0 to 1, after.stageIndex to after.sessionIndex)
        assertEquals(after, library.progress(profile, plan))
        assertEquals(Feedback.OK, store.result(h)!!.feedback)
        assertEquals(now, after.lastCompletedAt)
        assertEquals("start_12", after.recommendedNextSession)
        assertEquals(listOf(plan.id), library.startedPlans(profile).map { it.planId })
    }

    @Test
    fun `skip, choose and reset never start anything and keep the log`() {
        val plan = PlanCatalog.A
        val skipped = library.skip(profile, plan)
        assertEquals(0 to 1, skipped.stageIndex to skipped.sessionIndex)
        assertEquals(SessionStatus.SKIPPED, skipped.status)
        val chosen = library.choose(profile, plan, "main", 2, 1)
        assertEquals(PlanReason.CHOSEN, chosen.reason)
        assertEquals("walk_25", chosen.recommendedNextSession)
        assertEquals(chosen, library.progress(profile, plan))
        library.reset(profile, plan)
        assertEquals(PlanProgress.notStarted(plan), library.progress(profile, plan))
        assertTrue(library.log(profile, plan).isEmpty())
    }

    @Test
    fun `deleting a workout or a profile removes their library rows`() {
        val h = historyRow()
        val record = RunRecord("walk_30", 1, Variant.ADAPTED, SessionStatus.COMPLETED_ADAPTED, "ліміт", PlanRef("plan_a", "main", 3, 1), 1800)
        library.recordOutcome(profile, h, record)
        db.exec("DELETE FROM workout WHERE id = ?", listOf(h))
        assertNull(store.result(h))
        assertNull(library.log(profile, PlanCatalog.A).single().historyId, "журнал плану лишається, зв'язок з історією — null")
        library.setSpeed(profile, SpeedRef.E, 25, SpeedRange(10, 220))
        db.exec("DELETE FROM profile WHERE id = ?", listOf(profile))
        for (t in listOf("library_setting", "plan_progress", "plan_session_log")) {
            assertEquals(0, db.query("SELECT count(*) FROM $t") { it.long(0) }.single(), t)
        }
    }
}

class WorkoutLibraryStaleProgressTest {
    @Test
    fun `a stored pointer outside the current plan is clamped, an unknown track restarts the plan`() {
        val db = Jdbc(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
        HistorySchema.create(db)
        val store = WorkoutLibraryStore(db).also { it.ensureTables() }
        db.exec("INSERT INTO profile (name) VALUES ('Б')")
        val pid = db.query("SELECT id FROM profile") { it.long(0) }.single()
        val lib = WorkoutLibrary(store) { 1L }
        val plan = PlanCatalog.A
        store.saveProgress(pid, PlanProgress.notStarted(plan).copy(stageIndex = 40, sessionIndex = 9), 1)
        val p = lib.progress(pid, plan)
        assertEquals(3 to 2, p.stageIndex to p.sessionIndex)
        store.saveProgress(pid, PlanProgress.notStarted(plan).copy(trackId = "gone"), 2)
        assertEquals(PlanProgress.notStarted(plan), lib.progress(pid, plan))
        db.c.close()
    }
}
