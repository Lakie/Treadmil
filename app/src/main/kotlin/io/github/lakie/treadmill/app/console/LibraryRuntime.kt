package io.github.lakie.treadmill.app.console

import android.os.Handler
import android.util.Log
import io.github.lakie.treadmill.console.library.Feedback
import io.github.lakie.treadmill.console.library.RunRecord
import io.github.lakie.treadmill.console.library.WorkoutLibrary
import io.github.lakie.treadmill.console.library.WorkoutLibraryStore
import io.github.lakie.treadmill.console.library.WorkoutRunTracker
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.util.concurrent.CopyOnWriteArrayList

/** Опитування після тренування бібліотеки: чий запис, де в історії й журналі плану. */
data class PendingSurvey(val profileId: Long, val historyId: Long?, val logId: Long?, val record: RunRecord)

/**
 * Бібліотека тренувань у головному процесі (`docs/programs/workout-library.md`): сховище в тій
 * самій БД (`ConsoleDb`, таблиці додаються в `onOpen`), трекер запуску, опитування після заняття.
 * Нічого не шле на доріжку: команди — лише рушій програм з дотику людини (`ConsoleRuntime`).
 */
class LibraryRuntime internal constructor(db: ConsoleDb, private val main: Handler) {
    val library = WorkoutLibrary(WorkoutLibraryStore(HelperSqlDb(db)))
    val runs = WorkoutRunTracker()

    /** Остання відповідь, якої ще чекаємо (показується на «Програмах», доки людина не відповість чи не закриє). */
    var pendingSurvey: PendingSurvey? = null
        private set
    private val surveyListeners = CopyOnWriteArrayList<(PendingSurvey) -> Unit>()

    fun addSurveyListener(l: (PendingSurvey) -> Unit) {
        surveyListeners += l
    }

    fun removeSurveyListener(l: (PendingSurvey) -> Unit) {
        surveyListeners -= l
    }

    /**
     * Після збереження тренування (потік io): результат і журнал плану, потім опитування на
     * головному потоці. [historyId] null — тренування не збережено (запишемо лише журнал плану).
     */
    fun afterSaved(profileId: Long, historyId: Long?, record: RunRecord) {
        val logId = try {
            library.recordOutcome(profileId, historyId, record)
        } catch (e: RuntimeException) {
            Log.w(TAG, "запис результату", e)
            null
        }
        val survey = PendingSurvey(profileId, historyId, logId, record)
        main.post {
            pendingSurvey = survey
            surveyListeners.forEach { it(survey) }
        }
    }

    /** Відповідь опитування (з дотику). Повертає текст підказки про наступне заняття. */
    fun answer(survey: PendingSurvey, feedback: Feedback): String? {
        if (pendingSurvey == survey) pendingSurvey = null
        return try {
            library.answer(survey.profileId, survey.historyId, survey.logId, survey.record.plan?.planId, feedback)?.reason?.uk
        } catch (e: RuntimeException) {
            Log.w(TAG, "опитування", e)
            null
        }
    }

    fun dismissSurvey(survey: PendingSurvey) {
        if (pendingSurvey == survey) pendingSurvey = null
    }

    private companion object {
        const val TAG = "Library"
    }
}

/** [SqlDb] поверх [ConsoleDb]: база відкривається на першому зверненні (і після закриття — знову). */
internal class HelperSqlDb(private val helper: ConsoleDb) : SqlDb {
    private fun db() = AndroidSqlDb(helper.writableDatabase)

    override fun exec(sql: String, args: List<Any?>) = db().exec(sql, args)

    override fun execBatch(sql: String, rows: List<List<Any?>>) = db().execBatch(sql, rows)

    override fun <T> inTransaction(block: () -> T): T = db().inTransaction(block)

    override fun <T> query(sql: String, args: List<String>, row: (SqlRow) -> T): List<T> = db().query(sql, args, row)
}
