package io.github.lakie.treadmill.app.export

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import io.github.lakie.treadmill.app.console.ConsoleDb
import io.github.lakie.treadmill.app.service.HistoryAccessProvider
import io.github.lakie.treadmill.export.HistoryContract
import io.github.lakie.treadmill.export.HistoryQueries

/**
 * ContentProvider історії (ADR 0001, Р5, Р9) — **лише читання**. Контракт — [HistoryContract].
 *
 * Доступ (рішення замовника — лише зі згоди на консолі, як керування):
 * - `android:readPermission` — normal-дозвіл `READ_HISTORY`: лише заявка, без неї провайдер не
 *   відкривається взагалі;
 * - кожен `query` перевіряє згоду: пара пакет + сертифікат викликача має дозвіл «Історія» у
 *   сховищі дозволів `:link` (синхронно, [HistoryAccessProvider.check]); наш сертифікат — без
 *   діалогу. Немає згоди — `SecurityException`; запит згоди — `ITreadmill.requestHistoryAccess()`.
 *
 * Аргументи `query` перевіряє [HistoryQueries]: projection, selection і sortOrder
 * — лише відомі колонки й оператори, значення — тільки параметрами (без SQL-ін'єкцій).
 *
 * Живе в головному процесі консолі й ділить з нею [ConsoleDb].
 */
class HistoryProvider : ContentProvider() {
    private lateinit var matcher: UriMatcher

    override fun onCreate(): Boolean {
        // Найраніша точка процесу консолі: перше відкриття БД (перенесення семплів) — у фоні.
        ConsoleDb.warmUp(context!!)
        val authority = authority(context!!)
        matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(authority, HistoryContract.PATH_WORKOUTS, WORKOUTS)
            addURI(authority, "${HistoryContract.PATH_WORKOUTS}/#", WORKOUT)
            addURI(authority, "${HistoryContract.PATH_WORKOUTS}/#/${HistoryContract.PATH_SAMPLES}", SAMPLES)
            addURI(authority, HistoryContract.PATH_PROFILES, PROFILES)
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor {
        requireHistoryAccess()
        val limit = uri.getQueryParameter(HistoryContract.PARAM_LIMIT)
        val q = when (matcher.match(uri)) {
            WORKOUTS -> HistoryQueries.build(HistoryQueries.WORKOUTS, projection, selection, selectionArgs, sortOrder, limit)
            WORKOUT -> HistoryQueries.build(HistoryQueries.WORKOUTS, projection, selection, selectionArgs, sortOrder, limit, mapOf("id" to id(uri, 1)))
            SAMPLES -> HistoryQueries.build(HistoryQueries.SAMPLES, projection, selection, selectionArgs, sortOrder, limit, mapOf("workout_id" to id(uri, 1)))
            PROFILES -> HistoryQueries.build(HistoryQueries.PROFILES, projection, selection, selectionArgs, sortOrder, limit)
            else -> throw IllegalArgumentException("невідомий URI")
        }
        val c = ConsoleDb.get(context!!).readableDatabase.rawQuery(q.sql, q.args.toTypedArray())
        c.setNotificationUri(context!!.contentResolver, workoutsUri(context!!))
        return c
    }

    override fun getType(uri: Uri): String? {
        val authority = authority(context!!)
        return when (matcher.match(uri)) {
            WORKOUTS -> "vnd.android.cursor.dir/vnd.$authority.workout"
            WORKOUT -> "vnd.android.cursor.item/vnd.$authority.workout"
            SAMPLES -> "vnd.android.cursor.dir/vnd.$authority.sample"
            PROFILES -> "vnd.android.cursor.dir/vnd.$authority.profile"
            else -> null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException("лише читання")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int =
        throw UnsupportedOperationException("лише читання")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = throw UnsupportedOperationException("лише читання")

    /** Згода на консолі для викликача (свій процес — завжди). Помилка перевірки — відмова. */
    private fun requireHistoryAccess() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return
        val pkg = callingPackage ?: throw SecurityException("невідомий викликач")
        if (!HistoryAccessProvider.check(context!!, uid, pkg)) {
            throw SecurityException("немає згоди на історію: ITreadmill.requestHistoryAccess() і дозвіл на консолі")
        }
    }

    private fun id(uri: Uri, segment: Int): Long =
        uri.pathSegments.getOrNull(segment)?.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("ідентифікатор")

    companion object {
        private const val WORKOUTS = 1
        private const val WORKOUT = 2
        private const val SAMPLES = 3
        private const val PROFILES = 4

        fun authority(context: Context): String = context.packageName + HistoryContract.AUTHORITY_SUFFIX

        /** Спостерігачі провайдера підписуються на цей URI (зміни будь-якого тренування). */
        fun workoutsUri(context: Context): Uri = Uri.Builder().scheme("content").authority(authority(context)).path(HistoryContract.PATH_WORKOUTS).build()

        fun notifyChanged(context: Context) {
            context.contentResolver.notifyChange(workoutsUri(context), null)
        }
    }
}
