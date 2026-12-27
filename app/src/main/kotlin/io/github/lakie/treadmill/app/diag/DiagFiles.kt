package io.github.lakie.treadmill.app.diag

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import android.util.Log
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.diag.DiagServer
import io.github.lakie.treadmill.diag.DiagServerSettings
import io.github.lakie.treadmill.diag.DiagZip
import io.github.lakie.treadmill.diag.KeyValueStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Діагностичний журнал консолі в :app (docs/dev/debug-logs.md): каталог `files/diag/` спільний для
 * процесів головного (`main.log`) і `:link` (`link.log`), по 2 × 5 МБ.
 */
object DiagFiles {
    fun dir(context: Context): File = File(context.filesDir, "diag")

    /** Знімок logcat цього застосунку (на Android 6 застосунок бачить лише свої рядки). */
    fun logcat(): String {
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "5000").redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().use { r ->
            val sb = StringBuilder()
            var line = r.readLine()
            while (line != null && sb.length < MAX_LOGCAT_CHARS) {
                sb.append(line).append('\n')
                line = r.readLine()
            }
            sb.toString()
        }
        p.destroy() // logcat -d уже завершився; якщо обрізали за розміром — зупинити
        return text
    }

    fun extras(): Map<String, () -> String> = mapOf("logcat.txt" to ::logcat)

    fun zipName(): String = "treadmill-logs-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()) + ".zip"

    /** Zip журналів у [target]. Фоновий потік. */
    @Throws(IOException::class)
    fun writeZip(context: Context, target: File) {
        Diag.log?.flush(1_000)
        target.parentFile?.mkdirs()
        target.outputStream().use { DiagZip.write(it, dir(context), extras()) }
    }

    /** `Download/Treadmil/logs/` — потрібен дозвіл на сховище. */
    @Suppress("DEPRECATION")
    fun downloadsDir(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Treadmil/logs")

    private const val MAX_LOGCAT_CHARS = 4_000_000
}

/**
 * «Логи по мережі» в головному процесі: стан перемикача і PIN — у приватних prefs, тож сервер
 * піднімається знову після рестарту процесу чи перезавантаження. Автоматично не вимикається.
 */
object DiagNet {
    private var server: DiagServer? = null
    private val io = Executors.newSingleThreadExecutor()

    private fun store(context: Context): KeyValueStore {
        val prefs: SharedPreferences = context.getSharedPreferences("diag", Context.MODE_PRIVATE)
        return object : KeyValueStore {
            override fun get(key: String): String? = prefs.getString(key, null)
            override fun put(key: String, value: String?) {
                prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
            }
        }
    }

    fun settings(context: Context): DiagServerSettings = DiagServerSettings(store(context.applicationContext))

    val isRunning: Boolean get() = server?.isRunning == true

    /** Узгодити сервер зі збереженим перемикачем (старт процесу, зміна перемикача); у фоні. */
    fun apply(context: Context, done: () -> Unit = {}) {
        val app = context.applicationContext
        io.execute {
            applyNow(app)
            done()
        }
    }

    @Synchronized
    private fun applyNow(app: Context) {
        val s = settings(app)
        if (s.enabled && !isRunning) {
            val srv = DiagServer(DiagServer.DEFAULT_PORT, DiagFiles.dir(app), { settings(app).pin }, DiagFiles.extras())
            try {
                srv.start()
                server = srv
            } catch (e: IOException) {
                Log.w("Diag", "сервер журналу: ${e.javaClass.simpleName}")
                Diag.log("net", "не вдалося відкрити порт ${DiagServer.DEFAULT_PORT}: ${e.javaClass.simpleName}")
            }
        } else if (!s.enabled && server != null) {
            server?.close()
            server = null
        }
    }

    fun setEnabled(context: Context, on: Boolean, done: () -> Unit = {}) {
        settings(context).enabled = on
        Diag.log("net", if (on) "«Логи по мережі» увімкнено" else "«Логи по мережі» вимкнено")
        apply(context, done)
    }

    fun addresses(): List<String> = DiagServer.localAddresses().map { "$it:${DiagServer.DEFAULT_PORT}" }
}
