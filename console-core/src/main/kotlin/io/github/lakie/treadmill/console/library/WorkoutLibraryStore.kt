package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow

/** Що записати про тренування бібліотеки поруч із записом історії (`workout`). */
public data class RunRecord(
    val workoutId: String,
    val workoutVersion: Int,
    val variant: Variant,
    val status: SessionStatus,
    /** Відмінність від плану людською мовою; порожньо — виконано як заплановано. */
    val deviation: String,
    val plan: PlanRef?,
    val plannedSeconds: Int,
    val feedback: Feedback? = null,
)

/**
 * Таблиці бібліотеки тренувань у локальній БД консолі. Як `workout_sample` і `garmin_outbox` —
 * **додаткові** таблиці: `CREATE TABLE IF NOT EXISTS` з `SQLiteOpenHelper.onOpen`, `user_version`
 * лишається 1, тож збірка до бібліотеки після відкату OTA відкриває базу і просто не бачить їх.
 * Зовнішні ключі з каскадом: видалення профілю чи тренування (й старою збіркою) прибирає своє.
 *
 * - `library_setting` — особисті швидкості E/W/B/J/M/H/T, рівень, зона пульсу (ключ-значення на профіль);
 * - `plan_progress` — прогрес профілю в плані (розділ 8 специфікації);
 * - `plan_session_log` — журнал занять плану (для правила «два комфортні поспіль»);
 * - `workout_program` — тренування бібліотеки, варіант, відмінність від плану, зв'язок із планом.
 */
public class WorkoutLibraryStore(private val db: SqlDb) {
    public fun ensureTables() {
        db.inTransaction {
            CREATE.forEach { db.exec(it) }
        }
    }

    // ---------------------------------------------------------------- Налаштування

    public fun settings(profileId: Long): LibrarySettings {
        val values = db.query("SELECT key, value FROM library_setting WHERE profile_id = ?", listOf(profileId.toString())) { r ->
            (r.string(0) ?: "") to (r.string(1) ?: "")
        }.toMap()
        val speeds = SpeedRef.entries.mapNotNull { ref -> values[SPEED_PREFIX + ref.name]?.toIntOrNull()?.let { ref to it } }.toMap()
        val zone = values[KEY_HR_ZONE]?.split('-')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 && it[0] < it[1] }?.let { it[0]..it[1] }
        return LibrarySettings(PersonalSpeeds(speeds), Level.parse(values[KEY_LEVEL]), zone)
    }

    public fun setSpeed(profileId: Long, ref: SpeedRef, tenths: Int): Unit = put(profileId, SPEED_PREFIX + ref.name, tenths.toString())

    public fun setLevel(profileId: Long, level: Level?): Unit = if (level == null) remove(profileId, KEY_LEVEL) else put(profileId, KEY_LEVEL, level.code)

    public fun setHrZone(profileId: Long, zone: IntRange?): Unit =
        if (zone == null) remove(profileId, KEY_HR_ZONE) else put(profileId, KEY_HR_ZONE, "${zone.first}-${zone.last}")

    private fun put(profileId: Long, key: String, value: String) {
        db.exec("INSERT OR REPLACE INTO library_setting (profile_id, key, value) VALUES (?, ?, ?)", listOf(profileId, key, value))
    }

    private fun remove(profileId: Long, key: String) {
        db.exec("DELETE FROM library_setting WHERE profile_id = ? AND key = ?", listOf(profileId, key))
    }

    // ---------------------------------------------------------------- Прогрес планів

    public fun progress(profileId: Long, planId: String): PlanProgress? =
        db.query("$SELECT_PROGRESS WHERE profile_id = ? AND plan_id = ?", listOf(profileId.toString(), planId), ::progressRow).firstOrNull()

    /** Плани, які профіль почав, — найсвіжіші першими. */
    public fun allProgress(profileId: Long): List<PlanProgress> =
        db.query("$SELECT_PROGRESS WHERE profile_id = ? ORDER BY updated_at DESC", listOf(profileId.toString()), ::progressRow)

    public fun saveProgress(profileId: Long, p: PlanProgress, now: Long) {
        db.exec(
            """INSERT OR REPLACE INTO plan_progress (profile_id, plan_id, version, track_id, stage_index, session_index, status,
                last_completed_at, feedback, recommended_next, reason, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            listOf(
                profileId, p.planId, p.version, p.trackId, p.stageIndex, p.sessionIndex, p.status.code,
                p.lastCompletedAt, p.feedback?.code, p.recommendedNextSession, p.reason.name, now,
            ),
        )
    }

    public fun deleteProgress(profileId: Long, planId: String) {
        db.inTransaction {
            db.exec("DELETE FROM plan_progress WHERE profile_id = ? AND plan_id = ?", listOf(profileId, planId))
            db.exec("DELETE FROM plan_session_log WHERE profile_id = ? AND plan_id = ?", listOf(profileId, planId))
        }
    }

    private fun progressRow(r: SqlRow): PlanProgress = PlanProgress(
        planId = r.string(0) ?: "",
        version = r.long(1).toInt(),
        trackId = r.string(2) ?: PlanCatalog.MAIN,
        stageIndex = r.long(3).toInt(),
        sessionIndex = r.long(4).toInt(),
        status = SessionStatus.parse(r.string(5)),
        lastCompletedAt = if (r.isNull(6)) null else r.long(6),
        feedback = Feedback.parse(r.string(7)),
        recommendedNextSession = r.string(8),
        reason = PlanReason.entries.firstOrNull { it.name == r.string(9) } ?: PlanReason.START,
    )

    // ---------------------------------------------------------------- Журнал плану

    public fun log(profileId: Long, planId: String): List<PlanLogEntry> = db.query(
        """SELECT id, plan_id, track_id, stage_index, session_index, workout_key, status, feedback, completed_at, history_id
            FROM plan_session_log WHERE profile_id = ? AND plan_id = ? ORDER BY id""",
        listOf(profileId.toString(), planId),
    ) { r ->
        PlanLogEntry(
            id = r.long(0),
            planId = r.string(1) ?: "",
            trackId = r.string(2) ?: PlanCatalog.MAIN,
            stageIndex = r.long(3).toInt(),
            sessionIndex = r.long(4).toInt(),
            workoutId = r.string(5) ?: "",
            status = SessionStatus.parse(r.string(6)),
            feedback = Feedback.parse(r.string(7)),
            completedAt = r.long(8),
            historyId = if (r.isNull(9)) null else r.long(9),
        )
    }

    /** @return id запису журналу. */
    public fun addLog(profileId: Long, e: PlanLogEntry): Long = db.inTransaction {
        db.exec(
            """INSERT INTO plan_session_log (profile_id, plan_id, track_id, stage_index, session_index, workout_key, status, feedback,
                completed_at, history_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            listOf(profileId, e.planId, e.trackId, e.stageIndex, e.sessionIndex, e.workoutId, e.status.code, e.feedback?.code, e.completedAt, e.historyId),
        )
        db.query("SELECT last_insert_rowid()") { it.long(0) }.first()
    }

    public fun setLogFeedback(profileId: Long, logId: Long, feedback: Feedback) {
        db.exec("UPDATE plan_session_log SET feedback = ? WHERE id = ? AND profile_id = ?", listOf(feedback.code, logId, profileId))
    }

    // ---------------------------------------------------------------- Результат тренування

    public fun saveResult(historyId: Long, r: RunRecord) {
        db.exec(
            """INSERT OR REPLACE INTO workout_program (workout_id, workout_key, workout_version, variant, status, deviation,
                plan_id, track_id, stage_index, session_index, feedback, planned_s) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            listOf(
                historyId, r.workoutId, r.workoutVersion, r.variant.code, r.status.code, r.deviation,
                r.plan?.planId, r.plan?.trackId, r.plan?.stageIndex, r.plan?.sessionIndex, r.feedback?.code, r.plannedSeconds,
            ),
        )
    }

    public fun result(historyId: Long): RunRecord? = db.query(
        """SELECT workout_key, workout_version, variant, status, deviation, plan_id, track_id, stage_index, session_index, feedback, planned_s
            FROM workout_program WHERE workout_id = ?""",
        listOf(historyId.toString()),
    ) { r ->
        RunRecord(
            workoutId = r.string(0) ?: "",
            workoutVersion = r.long(1).toInt(),
            variant = Variant.parse(r.string(2)),
            status = SessionStatus.parse(r.string(3)),
            deviation = r.string(4) ?: "",
            plan = r.string(5)?.let { PlanRef(it, r.string(6) ?: PlanCatalog.MAIN, r.long(7).toInt(), r.long(8).toInt()) },
            plannedSeconds = r.long(10).toInt(),
            feedback = Feedback.parse(r.string(9)),
        )
    }.firstOrNull()

    public fun setResultFeedback(historyId: Long, feedback: Feedback) {
        db.exec("UPDATE workout_program SET feedback = ? WHERE workout_id = ?", listOf(feedback.code, historyId))
    }

    public companion object {
        public const val T_SETTING: String = "library_setting"
        public const val T_PROGRESS: String = "plan_progress"
        public const val T_LOG: String = "plan_session_log"
        public const val T_RESULT: String = "workout_program"

        private const val SPEED_PREFIX = "speed."
        private const val KEY_LEVEL = "level"
        private const val KEY_HR_ZONE = "hr_zone"

        private const val SELECT_PROGRESS = """SELECT plan_id, version, track_id, stage_index, session_index, status, last_completed_at,
            feedback, recommended_next, reason FROM plan_progress"""

        private val CREATE = listOf(
            """CREATE TABLE IF NOT EXISTS library_setting (
                profile_id INTEGER NOT NULL REFERENCES profile(id) ON DELETE CASCADE,
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                PRIMARY KEY (profile_id, key)
            )""",
            """CREATE TABLE IF NOT EXISTS plan_progress (
                profile_id INTEGER NOT NULL REFERENCES profile(id) ON DELETE CASCADE,
                plan_id TEXT NOT NULL,
                version INTEGER NOT NULL,
                track_id TEXT NOT NULL,
                stage_index INTEGER NOT NULL,
                session_index INTEGER NOT NULL,
                status TEXT NOT NULL,
                last_completed_at INTEGER,
                feedback TEXT,
                recommended_next TEXT,
                reason TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (profile_id, plan_id)
            )""",
            """CREATE TABLE IF NOT EXISTS plan_session_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id INTEGER NOT NULL REFERENCES profile(id) ON DELETE CASCADE,
                plan_id TEXT NOT NULL,
                track_id TEXT NOT NULL,
                stage_index INTEGER NOT NULL,
                session_index INTEGER NOT NULL,
                workout_key TEXT NOT NULL,
                status TEXT NOT NULL,
                feedback TEXT,
                completed_at INTEGER NOT NULL,
                history_id INTEGER REFERENCES workout(id) ON DELETE SET NULL
            )""",
            "CREATE INDEX IF NOT EXISTS plan_session_log_plan ON plan_session_log(profile_id, plan_id, id)",
            """CREATE TABLE IF NOT EXISTS workout_program (
                workout_id INTEGER PRIMARY KEY REFERENCES workout(id) ON DELETE CASCADE,
                workout_key TEXT NOT NULL,
                workout_version INTEGER NOT NULL,
                variant TEXT NOT NULL,
                status TEXT NOT NULL,
                deviation TEXT NOT NULL,
                plan_id TEXT,
                track_id TEXT,
                stage_index INTEGER,
                session_index INTEGER,
                feedback TEXT,
                planned_s INTEGER NOT NULL
            )""",
        )
    }
}
