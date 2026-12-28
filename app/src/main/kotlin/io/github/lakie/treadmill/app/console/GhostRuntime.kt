package io.github.lakie.treadmill.app.console

import android.util.Log
import io.github.lakie.treadmill.console.HistoryStore
import io.github.lakie.treadmill.console.SessionRecorder
import io.github.lakie.treadmill.console.WorkoutSummary
import io.github.lakie.treadmill.console.ghost.GhostCandidate
import io.github.lakie.treadmill.console.ghost.GhostComparison
import io.github.lakie.treadmill.console.ghost.GhostEventListener
import io.github.lakie.treadmill.console.ghost.GhostPicker
import io.github.lakie.treadmill.console.ghost.GhostRace
import io.github.lakie.treadmill.console.ghost.GhostStatus
import io.github.lakie.treadmill.console.ghost.GhostStore
import io.github.lakie.treadmill.console.ghost.GhostTrack
import io.github.lakie.treadmill.console.ghost.WorkoutGhostMeta
import java.util.concurrent.CopyOnWriteArrayList

/** Обраний суперник до старту. */
data class GhostChoice(val candidate: GhostCandidate, val track: GhostTrack, val label: String)

/** Результат змагання для підсумку й запису. */
data class GhostResult(val ghost: GhostCandidate, val comparison: GhostComparison)

/**
 * Ghost Runner у `:app` (`docs/dev/ghost-runner.md`): вибір суперника, змагання під час сесії,
 * підсумок і запис. **Лише відображення** — доступу до доріжки тут немає: лише секунди руху й
 * дистанція з [SessionRecorder].
 */
class GhostRuntime internal constructor(db: ConsoleDb, private val history: HistoryStore) {
    private val store = GhostStore(GhostSqlDb(db))

    /** Підписка голосового тренера (Voice Coach) на події привида. */
    val ghostEvents = CopyOnWriteArrayList<GhostEventListener>()
    private val dispatch = GhostEventListener { e -> ghostEvents.forEach { l -> runCatching { l.onGhostEvent(e) } } }

    /** Суперник для наступного тренування; null — вимкнено (за замовчуванням). */
    var choice: GhostChoice? = null
        private set
    private var race: GhostRace? = null
    private var sessionProgramId: String? = null

    /** Розрив під час тренування з привидом; null — без привида. */
    val status: GhostStatus? get() = race?.status

    /** Останній результат (для підсумку); скидається з початком нового тренування. */
    var lastResult: GhostResult? = null
        private set

    fun candidates(profileId: Long): List<GhostCandidate> {
        val programs = runCatching { store.programIds(profileId) }.getOrDefault(emptyMap())
        return history.list(profileId).map { e ->
            GhostCandidate(e.id, e.summary.startedAtMillis, e.summary.durationSeconds, e.summary.distanceMeters, programs[e.id])
        }
    }

    /** Обрати тренування [c] привидом; false — у ньому немає дистанції по секундах. */
    fun choose(c: GhostCandidate, label: String): Boolean {
        val track = history.get(c.workoutId)?.summary?.samples?.let(GhostTrack::of) ?: return false
        choice = GhostChoice(c, track, label)
        return true
    }

    /** Найкращий час на [meters] серед тренувань профілю; false — жодне не дійшло. */
    fun chooseBestForDistance(profileId: Long, meters: Int, label: String): Boolean {
        val tracks = candidates(profileId).take(MAX_SCAN).mapNotNull { c ->
            history.get(c.workoutId)?.summary?.samples?.let(GhostTrack::of)?.let { c to it }
        }
        val (c, t) = GhostPicker.bestForDistance(tracks, meters) ?: return false
        choice = GhostChoice(c, t, label)
        return true
    }

    fun clear() {
        choice = null
    }

    /** Кожен кадр: старт змагання з початком сесії, розрив — з власних лічильників сесії. */
    fun onFrame(recorder: SessionRecorder, programId: String?) {
        if (!recorder.isActive) return
        if (programId != null) sessionProgramId = programId
        val r = race ?: choice?.let { c ->
            lastResult = null
            GhostRace(c.track, dispatch).also { race = it }
        } ?: return
        r.onProgress(recorder.elapsedSeconds, recorder.distanceMeters)
    }

    /** Кінець сесії: результат порівняння; привид — на одне тренування. */
    fun onFinished(summary: WorkoutSummary): Pair<String?, GhostResult?> {
        val c = choice?.takeIf { race != null }
        val own = GhostTrack.of(summary.samples)
        val result = if (c != null && own != null) GhostComparison.of(own, c.track)?.let { GhostResult(c.candidate, it) } else null
        val program = sessionProgramId
        lastResult = result
        race = null
        if (c != null) choice = null
        sessionProgramId = null
        return program to result
    }

    /** Запис в історії (у фоновому потоці): програма і результат змагання. */
    fun save(workoutId: Long, programId: String?, result: GhostResult?) {
        if (programId == null && result == null) return
        try {
            store.save(
                WorkoutGhostMeta(
                    workoutId, programId,
                    ghostWorkoutId = result?.ghost?.workoutId,
                    ghostStartedAtMillis = result?.ghost?.startedAtMillis,
                    deltaSeconds = result?.comparison?.deltaSeconds,
                    deltaMeters = result?.comparison?.deltaMeters,
                ),
            )
        } catch (e: RuntimeException) {
            Log.w("Ghost", "запис", e)
        }
    }

    fun meta(workoutId: Long): WorkoutGhostMeta? = runCatching { store.get(workoutId) }.getOrNull()

    private companion object {
        /** Для «на дистанцію X» переглядаємо не більше стількох тренувань (семпли читаються з БД). */
        const val MAX_SCAN = 30
    }
}

/** [io.github.lakie.treadmill.export.SqlDb] поверх [ConsoleDb]: база відкривається на першому зверненні. */
private class GhostSqlDb(private val helper: ConsoleDb) : io.github.lakie.treadmill.export.SqlDb {
    private fun db() = AndroidSqlDb(helper.writableDatabase)

    override fun exec(sql: String, args: List<Any?>) = db().exec(sql, args)

    override fun execBatch(sql: String, rows: List<List<Any?>>) = db().execBatch(sql, rows)

    override fun <T> inTransaction(block: () -> T): T = db().inTransaction(block)

    override fun <T> query(sql: String, args: List<String>, row: (io.github.lakie.treadmill.export.SqlRow) -> T): List<T> = db().query(sql, args, row)
}
