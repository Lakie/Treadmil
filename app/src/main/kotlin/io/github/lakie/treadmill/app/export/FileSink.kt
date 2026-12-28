package io.github.lakie.treadmill.app.export

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Environment
import io.github.lakie.treadmill.console.HistoryEntry
import io.github.lakie.treadmill.export.ExportFormat
import io.github.lakie.treadmill.export.ExportSample
import io.github.lakie.treadmill.export.ExportSession
import io.github.lakie.treadmill.export.HistorySink
import io.github.lakie.treadmill.export.SinkResult
import java.io.File
import java.io.IOException
import java.util.TimeZone

/** Тренування з історії → сесія експорту (без профілю: ані імені, ані ваги). [notes] — `Activity/Notes` у TCX. */
fun HistoryEntry.toExportSession(notes: String? = null): ExportSession = with(summary) {
    ExportSession(
        startedAtMillis = startedAtMillis.coerceAtLeast(0),
        durationSeconds = durationSeconds.coerceAtLeast(0),
        distanceMeters = distanceMeters.coerceAtLeast(0),
        caloriesKcal = caloriesKcal.coerceAtLeast(0),
        avgHeartRateBpm = avgHeartRateBpm,
        maxHeartRateBpm = maxHeartRateBpm,
        samples = samples.map { ExportSample(it.second, it.speedTenthsKmh, it.inclinePercent, it.heartRateBpm, it.distanceMeters) },
        notes = notes,
    )
}

/**
 * Файловий приймач (ADR 0001, Р9, етап 5): `Download/Treadmil/` у спільному сховищі, TCX і CSV.
 * Файли не перезаписуються (`…-2.tcx`); запис через тимчасовий файл і перейменування — неповного
 * файлу з правильним ім'ям не буває. Дозвіл `WRITE_EXTERNAL_STORAGE` на Android 6 — runtime: його
 * просить лише дія людини ([StoragePermission]), сам приймач нічого не просить.
 *
 * Виклики — не з головного потоку.
 */
class FileSink(
    private val context: Context,
    private val formats: List<ExportFormat> = ExportFormat.entries,
    private val timeZone: () -> TimeZone = TimeZone::getDefault,
) : HistorySink {
    override val id: String = "file"

    override val isConfigured: Boolean get() = StoragePermission.granted(context)

    override fun export(session: ExportSession): SinkResult {
        if (!StoragePermission.granted(context)) return SinkResult.NeedsUser("немає дозволу на запис у сховище")
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return SinkResult.Retry("сховище недоступне")
        val dir = directory()
        if (!dir.isDirectory && !dir.mkdirs()) return SinkResult.Retry("не вдалося створити ${dir.path}")
        val offset = timeZone().getOffset(session.startedAtMillis)
        val written = ArrayList<File>()
        try {
            for (f in formats) written += write(dir, ExportFormat.fileName(session, offset, f), f.render(session))
        } catch (e: IOException) {
            return SinkResult.Retry(e.message ?: "помилка запису")
        }
        // Щоб файли було видно в «Завантаженнях» і через USB (MTP) одразу.
        MediaScannerConnection.scanFile(context, written.map { it.path }.toTypedArray(), null, null)
        return SinkResult.Done("${DIR_DISPLAY}/" + written.joinToString(", ") { it.name })
    }

    private fun write(dir: File, name: String, content: String): File {
        val target = unique(dir, name)
        val tmp = File(dir, ".${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("не вдалося зберегти ${target.name}")
        }
        return target
    }

    private fun unique(dir: File, name: String): File {
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        var f = File(dir, name)
        var n = 2
        while (f.exists()) f = File(dir, "$base-${n++}.$ext")
        return f
    }

    companion object {
        const val DIR_NAME = "Treadmil"
        const val DIR_DISPLAY = "Download/$DIR_NAME"

        fun directory(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR_NAME)
    }
}

/**
 * Runtime-дозвіл на запис у спільне сховище (Android 6, targetSdk 23). Просимо лише за дією людини
 * (кнопка «Експорт», перемикач автоекспорту). Усе — з головного потоку.
 */
object StoragePermission {
    const val PERMISSION = Manifest.permission.WRITE_EXTERNAL_STORAGE
    const val REQUEST_CODE = 0x5e7
    private var pending: ((Boolean) -> Unit)? = null

    fun granted(context: Context): Boolean = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Дозвіл є — [then] одразу; інакше системний запит, а [then] — з його результатом. */
    fun request(activity: Activity, then: (granted: Boolean) -> Unit) {
        if (granted(activity)) {
            then(true)
            return
        }
        pending = then
        activity.requestPermissions(arrayOf(PERMISSION), REQUEST_CODE)
    }

    /** З `Activity.onRequestPermissionsResult`. @return true, якщо це був наш запит. */
    fun onResult(requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != REQUEST_CODE) return false
        val then = pending
        pending = null
        then?.invoke(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
        return true
    }
}
