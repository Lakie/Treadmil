package io.github.lakie.treadmill.console

import io.github.lakie.treadmill.export.SqlDb

/** Тренування, якому час виправлено: id і профіль (для Garmin і автоекспорту після виправлення). */
public data class FixedWorkout(val workoutId: Long, val profileId: Long, val startedAtMillis: Long)

/**
 * Тренування з невідомим часом (docs/dev/clock.md): годинник R804 не мав часу з мережі, коли
 * тренування почалось і закінчилось. Таблиця `workout_clock` — **додаткова** (як `workout_sample`,
 * `user_version` не змінюється); рядок є — час невідомий. Тримаємо монотонний початок
 * (`elapsedRealtime`) і мітку завантаження: щойно годинник став валідним у тому ж завантаженні,
 * [fix] перераховує `workout.started_at` і прибирає рядок. Після перезавантаження монотонний
 * відлік інший — такий запис лишається «час невідомий» назавжди (але зберігається).
 */
public class ClockFixStore(private val db: SqlDb) {
    public fun ensureTable() {
        db.exec(CREATE)
    }

    public fun markUnknown(workoutId: Long, startedMonoMillis: Long, bootId: String?) {
        db.exec(
            "INSERT OR REPLACE INTO workout_clock (workout_id, started_mono, boot_id) VALUES (?, ?, ?)",
            listOf(workoutId, startedMonoMillis, bootId),
        )
    }

    public fun isUnknown(workoutId: Long): Boolean =
        db.query("SELECT 1 FROM workout_clock WHERE workout_id = ?", listOf(workoutId.toString())) { true }.isNotEmpty()

    /**
     * Годинник став валідним: [nowWall] і [nowMono] — одна мить. Виправляє записи цього
     * завантаження ([bootId]; без мітки — лише якщо монотонний відлік не міг скинутись).
     */
    public fun fix(nowWall: Long, nowMono: Long, bootId: String?): List<FixedWorkout> = db.inTransaction {
        val rows = db.query(
            "SELECT c.workout_id, w.profile_id, c.started_mono, c.boot_id, w.duration_s FROM workout_clock c JOIN workout w ON w.id = c.workout_id",
        ) { r -> Row(r.long(0), r.long(1), r.long(2), r.string(3), r.long(4)) }
        val fixed = ArrayList<FixedWorkout>()
        for (r in rows) {
            val sameBoot = if (r.bootId != null && bootId != null) r.bootId == bootId else r.startedMono + r.durationSeconds * 1000L <= nowMono
            if (!sameBoot || r.startedMono > nowMono) continue
            val startedAt = nowWall - (nowMono - r.startedMono)
            db.exec("UPDATE workout SET started_at = ? WHERE id = ?", listOf(startedAt, r.workoutId))
            db.exec("DELETE FROM workout_clock WHERE workout_id = ?", listOf(r.workoutId))
            fixed += FixedWorkout(r.workoutId, r.profileId, startedAt)
        }
        fixed
    }

    private class Row(val workoutId: Long, val profileId: Long, val startedMono: Long, val bootId: String?, val durationSeconds: Long)

    public companion object {
        public const val TABLE: String = "workout_clock"

        private const val CREATE = """CREATE TABLE IF NOT EXISTS workout_clock (
            workout_id INTEGER PRIMARY KEY REFERENCES workout(id) ON DELETE CASCADE,
            started_mono INTEGER NOT NULL,
            boot_id TEXT
        )"""
    }
}
