package io.github.lakie.treadmill.diag

import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Zip журналів: усі `*.log` з каталогу журналу (обидва процеси) і додаткові текстові файли
 * (наприклад, знімок logcat), уже відфільтровані [Redact] порядково.
 */
public object DiagZip {
    public fun write(out: OutputStream, logDir: File, extras: Map<String, () -> String> = emptyMap()) {
        ZipOutputStream(out).use { zip ->
            logDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }.orEmpty().sortedBy { it.name }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            for ((name, text) in extras) {
                val body = try {
                    text().lineSequence().joinToString("\n") { Redact.line(it) }
                } catch (e: Exception) {
                    "не вдалося: ${e.javaClass.simpleName}"
                }
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }
}
