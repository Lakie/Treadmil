package io.github.lakie.treadmill.app.export

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import io.github.lakie.treadmill.export.ExportFormat
import java.io.File
import java.io.FileNotFoundException

/**
 * Віддає файл експорту іншому застосунку через `content://` з тимчасовим дозволом
 * (`FLAG_GRANT_READ_URI_PERMISSION`) — те саме, що `androidx.core.content.FileProvider`, але без
 * androidx: у проєкті немає жодної androidx-залежності, а версії закріплені (ADR Р2, minSdk 23).
 *
 * Не експортується; читати можна лише URI, на який людина сама дала дозвіл кнопкою «Поділитися».
 * Тільки читання, тільки файли з `cache/share/` з безпечним іменем ([ExportFormat.isSafeFileName]).
 */
class ShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor {
        val file = resolve(uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) file.name else file.length() })
        }
    }

    override fun getType(uri: Uri): String? {
        val name = uri.lastPathSegment ?: return null
        if (name.endsWith(".zip")) return "application/zip" // журнали для дебагу (docs/dev/debug-logs.md)
        return ExportFormat.entries.firstOrNull { name.endsWith("." + it.extension) }?.mimeType
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("лише читання")
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = throw UnsupportedOperationException()

    private fun resolve(uri: Uri): File {
        val segments = uri.pathSegments
        if (uri.authority != authority(context!!) || segments.size != 2 || segments[0] != DIR) throw FileNotFoundException("невідомий URI")
        val name = segments[1]
        if (!ExportFormat.isSafeFileName(name)) throw FileNotFoundException("ім'я файлу")
        val dir = dir(context!!)
        val file = File(dir, name)
        if (file.canonicalFile.parentFile != dir.canonicalFile || !file.isFile) throw FileNotFoundException(name)
        return file
    }

    companion object {
        private const val DIR = "share"
        private const val MAX_AGE_MS = 24 * 3_600_000L

        fun authority(context: Context): String = context.packageName + ".share"

        /** Каталог файлів «Поділитися»; старі (понад добу) прибираються при кожному новому. */
        fun dir(context: Context): File = File(context.cacheDir, DIR)

        fun uri(context: Context, file: File): Uri =
            Uri.Builder().scheme("content").authority(authority(context)).appendPath(DIR).appendPath(file.name).build()

        fun cleanup(context: Context, now: Long) {
            dir(context).listFiles()?.forEach { if (now - it.lastModified() > MAX_AGE_MS) it.delete() }
        }
    }
}
