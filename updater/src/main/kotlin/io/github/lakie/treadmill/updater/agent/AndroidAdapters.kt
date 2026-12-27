package io.github.lakie.treadmill.updater.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import io.github.lakie.treadmill.link.TreadmillLink
import io.github.lakie.treadmill.serial.SerialPort
import io.github.lakie.treadmill.updater.ApkInfo
import io.github.lakie.treadmill.updater.ApkInspector
import io.github.lakie.treadmill.updater.ChangeLog
import io.github.lakie.treadmill.updater.GateClassifier
import io.github.lakie.treadmill.updater.InstallResult
import io.github.lakie.treadmill.updater.Installer
import io.github.lakie.treadmill.updater.OtaChannel
import io.github.lakie.treadmill.updater.OtaHttp
import io.github.lakie.treadmill.updater.Packages
import io.github.lakie.treadmill.updater.PendingInstall
import io.github.lakie.treadmill.updater.PortProbe
import io.github.lakie.treadmill.updater.TreadmillGate
import io.github.lakie.treadmill.updater.UpdateStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.net.ssl.X509TrustManager

/** OkHttp з довірою «система + вбудовані корені» (Р7.2). Лише GET, з обмеженням розміру. */
class OkHttpOta(trust: X509TrustManager) : OtaHttp {
    private val client = OkHttpClient.Builder()
        .sslSocketFactory(io.github.lakie.treadmill.updater.BundledTrust.sslContext(trust).socketFactory, trust)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        // Редирект з HTTPS на HTTP заборонено.
        .followSslRedirects(false)
        .build()

    override fun get(url: String, maxBytes: Int): ByteArray =
        open(url, maxBytes.toLong()) { input -> readLimited(input, maxBytes.toLong()).toByteArray() }

    override fun download(url: String, target: File, maxBytes: Long) {
        open(url, maxBytes) { input ->
            target.outputStream().use { out ->
                val buffer = ByteArray(BUFFER)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("файл більший за $maxBytes байтів")
                    out.write(buffer, 0, n)
                }
            }
        }
    }

    private fun <T> open(url: String, maxBytes: Long, body: (InputStream) -> T): T {
        val request = Request.Builder().url(url).header("User-Agent", "treadmill-updater").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} для $url")
            val b = response.body ?: throw IOException("порожня відповідь")
            if (b.contentLength() > maxBytes) throw IOException("відповідь більша за $maxBytes байтів")
            return b.byteStream().use(body)
        }
    }

    private fun readLimited(input: InputStream, max: Long): java.io.ByteArrayOutputStream {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > max) throw IOException("відповідь більша за $max байтів")
            out.write(buffer, 0, n)
        }
        return out
    }

    private companion object {
        const val BUFFER = 64 * 1024
    }
}

class AndroidPackages(private val context: Context) : Packages {
    override fun versionCode(packageName: String): Int? = try {
        context.packageManager.getPackageInfo(packageName, 0).versionCode
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    override fun apkPath(packageName: String): String? = try {
        context.packageManager.getApplicationInfo(packageName, 0).sourceDir
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}

/**
 * Встановлення за Р7.5. Основний спосіб — **c**: системний діалог `ACTION_INSTALL_PACKAGE`,
 * який агент відкриває лише за кнопкою людини «Встановити (доріжка стоїть)», коли гейт і
 * `prepareForUpdate` підтвердили спокій. Спосіб a (`su 0 pm install`) на R804 недоступний:
 * `su: not allowed` для uid застосунку (П7 = FAIL, 27.12.2026), тож тихого шляху немає.
 * Спосіб b (priv-app) — окреме рішення замовника.
 *
 * Для діалогу в Android 6 має бути ввімкнено «Невідомі джерела»
 * (`settings put secure install_non_market_apps 1`), інакше система покаже блокування.
 */
class SystemInstaller(private val context: Context) : Installer {
    override fun silentAvailable(): Boolean = false

    override fun install(apk: File, allowDowngrade: Boolean): InstallResult =
        InstallResult(false, "тихого встановлення немає (спосіб c — системний діалог за кнопкою)")

    /** Діалог відкриває [InstallPromptActivity]: гейт ще раз, `startActivityForResult`, журнал результату. */
    override fun installInteractively(apk: File): Boolean = try {
        // До API 24 file:// дозволено; інсталятор (інший uid) має прочитати файл, тож
        // кожен каталог від files/ до файла потребує права проходу (x) для всіх, а сам файл —
        // читання. Без цього інсталятор бачить Permission denied і показує «Parse error»
        // (R804, 27.12.2026: files/ota мав 0700). Вміст каталогів не перелічується (без r).
        Agent.installProgress = Agent.PROGRESS_PREPARING
        apk.setReadable(true, false)
        val files = context.filesDir.canonicalFile
        val stop = files.parentFile
        var dir = apk.canonicalFile.parentFile
        while (dir != null && dir != stop && dir.path.startsWith(files.path)) {
            dir.setExecutable(true, false)
            dir = dir.parentFile
        }
        context.startActivity(
            Intent(context, InstallPromptActivity::class.java)
                .putExtra(InstallPromptActivity.EXTRA_APK, apk.absolutePath)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (_: RuntimeException) {
        false
    }
}

/** Стан агента в SharedPreferences. */
class PrefsStore(context: Context, private val defaultChannel: OtaChannel) : UpdateStore {
    private val prefs = context.getSharedPreferences("updater", Context.MODE_PRIVATE)

    override var channel: OtaChannel
        get() = parseChannel(prefs.getString(KEY_CHANNEL, null)) ?: defaultChannel
        set(value) = prefs.edit().putString(KEY_CHANNEL, formatChannel(value)).apply()

    override var pending: PendingInstall?
        get() {
            val raw = prefs.getString(KEY_PENDING, null) ?: return null
            val p = raw.split('\u0001')
            if (p.size != PENDING_FIELDS) return null
            return PendingInstall(
                packageName = p[0],
                newVersionCode = p[1].toIntOrNull() ?: return null,
                previousVersionCode = p[2].toIntOrNull(),
                previousApkPath = p[3].ifEmpty { null },
                installedAtMillis = p[4].toLongOrNull() ?: return null,
                startsWithoutHealth = p[5].toIntOrNull() ?: 0,
            )
        }
        set(value) {
            val raw = value?.let {
                listOf(it.packageName, it.newVersionCode, it.previousVersionCode ?: "", it.previousApkPath ?: "", it.installedAtMillis, it.startsWithoutHealth)
                    .joinToString("\u0001")
            }
            prefs.edit().putString(KEY_PENDING, raw).commit()
        }

    override var badVersions: Set<Int>
        get() = prefs.getString(KEY_BAD, "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
        set(value) = prefs.edit().putString(KEY_BAD, value.sorted().takeLast(MAX_BAD).joinToString(",")).apply()

    override var healthyVersionCode: Int?
        get() = prefs.getInt(KEY_HEALTHY, -1).takeIf { it >= 0 }
        set(value) = prefs.edit().putInt(KEY_HEALTHY, value ?: -1).apply()

    companion object {
        private const val KEY_CHANNEL = "channel"
        private const val KEY_PENDING = "pending"
        private const val KEY_BAD = "bad"
        private const val KEY_HEALTHY = "healthy"
        private const val PENDING_FIELDS = 6
        private const val MAX_BAD = 50

        /** `stable` або `dev:<гілка>`. */
        fun parseChannel(raw: String?): OtaChannel? = when {
            raw == null -> null
            raw == "stable" -> OtaChannel.Stable
            raw.startsWith("dev:") && raw.length > 4 -> OtaChannel.Dev(raw.substring(4).trim())
            else -> null
        }

        fun formatChannel(c: OtaChannel): String = when (c) {
            OtaChannel.Stable -> "stable"
            is OtaChannel.Dev -> "dev:" + c.branch
        }
    }
}

/**
 * Запасний зонд для гейту Р7.4 — лише коли сервіс доріжки недоступний або працює на емуляторі
 * ([io.github.lakie.treadmill.updater.GateResolver]): порт лише на читання протягом [PROBE_MS] мс.
 * Поки порт тримає сервіс, агент його не відкриває (два читачі ділять байти).
 */
class SerialGate(private val changes: ChangeLog) {
    private fun log(state: String, message: String) {
        changes.log(KEY, state, message)
    }

    fun probe(): TreadmillGate = GateClassifier.classify(probePort())

    fun probePort(): PortProbe {
        val port = try {
            SerialPort.openReadOnly()
        } catch (e: IOException) {
            log("open:${e.message}", "порт доріжки не відкрився: ${e.message}")
            return PortProbe(opened = false)
        } catch (e: UnsatisfiedLinkError) {
            log("jni:${e.message}", "JNI порту недоступний: ${e.message}")
            return PortProbe(opened = false)
        }
        val link = TreadmillLink()
        var bytes = 0L
        var readError = false
        try {
            val buffer = ByteArray(BUFFER)
            val end = System.nanoTime() + PROBE_MS * NANOS_PER_MS
            while (System.nanoTime() < end) {
                val n = port.read(buffer, READ_TIMEOUT_MS)
                if (n < 0) {
                    readError = true
                    break
                }
                if (n > 0) {
                    bytes += n
                    link.onBytes(buffer, 0, n, port.lastReadNanos)
                }
            }
        } catch (e: IOException) {
            readError = true
            log("read:${e.message}", "читання порту: ${e.message}")
        } finally {
            port.close()
        }
        val s = link.snapshot(System.nanoTime())
        val probe = PortProbe(opened = true, readError = readError, bytesRead = bytes, safeIdle = s.safeForUpdate)
        val gate = GateClassifier.classify(probe)
        // У журнал — лише зміна (рухається ↔ стоїть, помилка), не кожна перевірка; байти — не стан.
        log("$gate ${s.connection} ${s.motion} $readError", "зонд порту: $gate (байтів $bytes, ${s.connection}, ${s.motion})")
        return probe
    }

    private companion object {
        const val KEY = "probe"
        const val PROBE_MS = 4_500L
        const val READ_TIMEOUT_MS = 200
        const val BUFFER = 256
        const val NANOS_PER_MS = 1_000_000L
    }
}

/** Пакет, versionCode і сертифікати APK до встановлення (Р7.3 п.1). */
class AndroidApkInspector(private val context: Context) : ApkInspector {
    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION") // GET_SIGNATURES — єдиний варіант на API 23
    override fun inspect(apk: File): ApkInfo? {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES) ?: return null
        val signers = info.signatures?.map { sha256(it.toByteArray()) }?.toSet().orEmpty()
        return ApkInfo(info.packageName ?: return null, info.versionCode, signers)
    }

    companion object {
        fun sha256(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** Сертифікати самого агента — APK з маніфесту мусять мати саме їх. */
        @SuppressLint("PackageManagerGetSignatures")
        @Suppress("DEPRECATION")
        fun ownSigners(context: Context): Set<String> =
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                .signatures?.map { sha256(it.toByteArray()) }?.toSet().orEmpty()
    }
}

/** Журнал агента у файлі (для сторінки агента); обрізається до останньої половини при 256 КБ. */
class FileLog(context: Context) {
    private val file = File(context.filesDir, "updater.log")

    @Synchronized
    fun append(line: String) {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        if (file.length() > MAX_BYTES) {
            val text = file.readText()
            file.writeText(text.substring(text.length / 2))
        }
        file.appendText("$stamp $line\n")
        android.util.Log.i("TreadmillOta", line)
    }

    @Synchronized
    fun tail(lines: Int): String = if (file.isFile) file.readLines().takeLast(lines).joinToString("\n") else ""

    private companion object {
        const val MAX_BYTES = 256 * 1024L
    }
}
