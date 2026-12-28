package io.github.lakie.treadmill.app.update

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Дотики до екрана консолі — для умови автооновлення «без дотиків ≥ 15 хв»
 * (`docs/dev/auto-update.md`). До першого дотику відлік іде від старту процесу консолі: консоль
 * щойно (пере)запустилась — це теж «нещодавно».
 */
object ConsoleTouches {
    @Volatile
    private var lastTouchElapsed = SystemClock.elapsedRealtime()

    fun touched() {
        lastTouchElapsed = SystemClock.elapsedRealtime()
    }

    fun idleMillis(): Long = SystemClock.elapsedRealtime() - lastTouchElapsed
}

/**
 * Інші причини не ставити оновлення зараз (наприклад, маршрут): кожна функція повертає текст
 * причини або null. Реєструється з головного процесу консолі; викликається в головному потоці.
 */
object UpdateBlockers {
    val sources = CopyOnWriteArrayList<() -> String?>()

    fun reason(): String? = sources.firstNotNullOfOrNull { runCatching(it).getOrNull() }
}

/**
 * Стан консолі для агента оновлень (`:updater`, автооновлення): сесія, програма, інша причина,
 * час від дотику. Лише `call("state")` і лише від застосунку з нашим сертифікатом. Нічого не
 * змінює й доріжці нічого не шле. Відповіді немає (консоль зависла, > 2 с) — агент не ставить.
 */
class ConsoleStateProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (ctx.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            throw SecurityException("лише застосунки з сертифікатом консолі")
        }
        if (method != METHOD_STATE) return null
        val latch = CountDownLatch(1)
        val out = Bundle()
        // Стан консолі живе в головному потоці.
        Handler(Looper.getMainLooper()).post {
            try {
                val rt = ConsoleRuntime.get(ctx)
                out.putBoolean("session", rt.recorder.isActive)
                out.putBoolean("program", rt.programs.status.active)
                UpdateBlockers.reason()?.let { out.putString("blocker", it) }
                out.putLong("idleMs", ConsoleTouches.idleMillis())
            } finally {
                latch.countDown()
            }
        }
        return if (latch.await(WAIT_MS, TimeUnit.MILLISECONDS) && out.containsKey("idleMs")) out else null
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val METHOD_STATE = "state"
        const val WAIT_MS = 2_000L
    }
}
