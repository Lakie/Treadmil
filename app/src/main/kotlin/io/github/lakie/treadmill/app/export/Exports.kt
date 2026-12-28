package io.github.lakie.treadmill.app.export

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.lakie.treadmill.console.HistoryStore
import io.github.lakie.treadmill.export.ExportFormat
import io.github.lakie.treadmill.export.SinkResult
import java.io.File
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Експорт тренувань (етап 5): у файл, «Поділитися», автоекспорт. Файли пишуться у фоновому потоці,
 * результат — у головному. Сесія йде назовні лише з дії людини: кнопки на сторінці тренування або
 * автоекспорту, який людина ввімкнула сама (за замовчуванням вимкнено).
 *
 * Жодних команд доріжці: лише читання історії.
 */
class Exports(
    private val context: Context,
    private val history: HistoryStore,
    private val prefs: SharedPreferences,
    /** Нотатка TCX до тренування (віртуальний маршрут); викликається у фоновому потоці. */
    private val notes: (Long) -> String? = { null },
) {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val fileSink = FileSink(context)

    /** Час тренування невідомий (годинник без RTC, docs/dev/clock.md): лише CSV, TCX — після виправлення часу. */
    private val csvOnlySink = FileSink(context, listOf(ExportFormat.CSV))

    var autoExport: Boolean
        get() = prefs.getBoolean(KEY_AUTO_EXPORT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_EXPORT, value).apply()
        }

    /** «Експорт» → TCX і CSV у `Download/Treadmil/`. Дозвіл має бути вже отриманий ([StoragePermission.request]). */
    fun toDownloads(workoutId: Long, done: (SinkResult) -> Unit) {
        io.execute {
            val r = try {
                history.get(workoutId)?.let { e ->
                    (if (e.summary.timeKnown) fileSink else csvOnlySink).export(e.toExportSession(notes(workoutId)))
                } ?: SinkResult.Failed("тренування не знайдено")
            } catch (e: RuntimeException) {
                Log.w(TAG, "експорт", e)
                SinkResult.Failed(e.message ?: e.javaClass.simpleName)
            }
            main.post { done(r) }
        }
    }

    /**
     * Після збереження тренування (з фонового потоку консолі). Лише якщо людина ввімкнула
     * автоекспорт і дозвіл уже є: без дії людини дозвіл не просимо.
     */
    fun afterSaved(workoutId: Long) {
        if (!autoExport) return
        if (!fileSink.isConfigured) {
            Log.i(TAG, "автоекспорт пропущено: немає дозволу на сховище")
            return
        }
        io.execute {
            try {
                val e = history.get(workoutId)
                // Без часу з мережі — пізніше: ConsoleRuntime викличе afterSaved, коли час виправлять.
                val r = if (e?.summary?.timeKnown == false) "чекає на час з мережі" else e?.let { fileSink.export(it.toExportSession(notes(workoutId))) }
                Log.i(TAG, "автоекспорт: $r")
            } catch (e: RuntimeException) {
                Log.w(TAG, "автоекспорт", e)
            }
        }
    }

    /**
     * «Поділитися»: файл у `cache/share/` і `ACTION_SEND` з `content://` і тимчасовим дозволом на
     * читання (лише для застосунку, який людина вибере). Дозвіл на сховище не потрібен.
     */
    fun share(activity: Activity, workoutId: Long, format: ExportFormat, failed: (String) -> Unit) {
        io.execute {
            val file = try {
                history.get(workoutId)?.takeIf { it.summary.timeKnown || format != ExportFormat.TCX }?.let { e ->
                    val s = e.toExportSession(notes(workoutId))
                    writeShareFile(ExportFormat.fileName(s, TimeZone.getDefault().getOffset(s.startedAtMillis), format), format.render(s))
                }
            } catch (e: IOException) {
                Log.w(TAG, "поділитися", e)
                null
            } catch (e: RuntimeException) {
                Log.w(TAG, "поділитися", e)
                null
            }
            main.post {
                if (file == null) {
                    failed("Не вдалося підготувати файл")
                    return@post
                }
                val uri = ShareProvider.uri(context, file)
                val send = Intent(Intent.ACTION_SEND)
                    .setType(format.mimeType)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, file.name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = ClipData.newRawUri(file.name, uri)
                try {
                    activity.startActivity(Intent.createChooser(send, "Поділитися тренуванням").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: ActivityNotFoundException) {
                    failed("Немає застосунку, щоб поділитися")
                }
            }
        }
    }

    private fun writeShareFile(name: String, content: String): File {
        ShareProvider.cleanup(context, System.currentTimeMillis())
        val dir = ShareProvider.dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cache/share")
        return File(dir, name).apply { writeText(content, Charsets.UTF_8) }
    }

    companion object {
        private const val TAG = "Export"
        const val KEY_AUTO_EXPORT = "export.auto"
    }
}
