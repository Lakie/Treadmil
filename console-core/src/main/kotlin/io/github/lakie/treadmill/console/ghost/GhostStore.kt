package io.github.lakie.treadmill.console.ghost

import io.github.lakie.treadmill.export.SqlDb

/** Що записано про тренування для привида: програма (для «того самого») і результат змагання. */
public data class WorkoutGhostMeta(
    val workoutId: Long,
    /** Програма чи тренування бібліотеки; null — вільний біг. */
    val programId: String?,
    /** Тренування-привид; null — без привида. */
    val ghostWorkoutId: Long? = null,
    /** Дата привида (позначка «з привидом (тренування від <дата>)» живе й після видалення привида). */
    val ghostStartedAtMillis: Long? = null,
    val deltaSeconds: Int? = null,
    val deltaMeters: Int? = null,
)

/**
 * Таблиця `workout_meta` — **додаткова**, як `workout_sample`: `user_version` не змінюється, стара
 * збірка після відкату OTA її просто не бачить; каскадне видалення разом з тренуванням.
 */
public class GhostStore(private val db: SqlDb) {
    public fun ensureTable() {
        db.exec(CREATE)
    }

    public fun save(meta: WorkoutGhostMeta) {
        db.exec(
            "INSERT OR REPLACE INTO workout_meta (workout_id, program_id, ghost_workout_id, ghost_started_at, delta_s, delta_m) VALUES (?, ?, ?, ?, ?, ?)",
            listOf(meta.workoutId, meta.programId, meta.ghostWorkoutId, meta.ghostStartedAtMillis, meta.deltaSeconds, meta.deltaMeters),
        )
    }

    public fun get(workoutId: Long): WorkoutGhostMeta? =
        db.query("$SELECT WHERE workout_id = ?", listOf(workoutId.toString()), ::row).firstOrNull()

    /** id програми для кожного тренування профілю, що має запис. */
    public fun programIds(profileId: Long): Map<Long, String> =
        db.query(
            "SELECT m.workout_id, m.program_id FROM workout_meta m JOIN workout w ON w.id = m.workout_id WHERE w.profile_id = ? AND m.program_id IS NOT NULL",
            listOf(profileId.toString()),
        ) { r -> r.long(0) to (r.string(1) ?: "") }.toMap()

    private fun row(r: io.github.lakie.treadmill.export.SqlRow) = WorkoutGhostMeta(
        workoutId = r.long(0),
        programId = r.string(1),
        ghostWorkoutId = if (r.isNull(2)) null else r.long(2),
        ghostStartedAtMillis = if (r.isNull(3)) null else r.long(3),
        deltaSeconds = if (r.isNull(4)) null else r.long(4).toInt(),
        deltaMeters = if (r.isNull(5)) null else r.long(5).toInt(),
    )

    private companion object {
        const val CREATE = """CREATE TABLE IF NOT EXISTS workout_meta (
            workout_id INTEGER PRIMARY KEY REFERENCES workout(id) ON DELETE CASCADE,
            program_id TEXT,
            ghost_workout_id INTEGER,
            ghost_started_at INTEGER,
            delta_s INTEGER,
            delta_m INTEGER
        )"""
        const val SELECT = "SELECT workout_id, program_id, ghost_workout_id, ghost_started_at, delta_s, delta_m FROM workout_meta"
    }
}
