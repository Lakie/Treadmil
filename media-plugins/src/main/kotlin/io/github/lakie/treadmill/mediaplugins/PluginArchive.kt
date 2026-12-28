package io.github.lakie.treadmill.mediaplugins

import io.github.lakie.treadmill.usbmedia.MediaKind
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Константи формату — копія з `:media-plugin-api` (PluginContract); збіг перевіряє тест. */
public object PluginFormat {
    public const val CONTRACT_VERSION: Int = 1
    public const val ARCHIVE_EXTENSION: String = "tplug"
    public const val MANIFEST: String = "plugin.json"
    public const val SIGNATURE: String = "plugin.sig"
    public const val PUBLIC_KEY: String = "plugin.pub"

    public const val STATE_IDLE: Int = 0
    public const val STATE_PREPARING: Int = 1
    public const val STATE_READY: Int = 2
    public const val STATE_PLAYING: Int = 3
    public const val STATE_PAUSED: Int = 4
    public const val STATE_COMPLETED: Int = 5
    public const val STATE_ERROR: Int = 6

    public const val MAX_ENTRIES: Int = 256
    /** Межа і для розміру архіву, і для суми розпакованих файлів. */
    public const val MAX_TOTAL_BYTES: Long = 64L * 1024 * 1024
    public const val MAX_MANIFEST_BYTES: Int = 64 * 1024
    public const val MAX_KEY_BYTES: Int = 2 * 1024

    /** Найбільший допустимий коефіцієнт стиснення файлу (dex і .so стискаються в 2–4 рази). */
    public const val MAX_COMPRESSION_RATIO: Long = 100
    /** Файли, менші за це, не перевіряються на коефіцієнт (дрібниці на кшталт LICENSE). */
    public const val RATIO_FREE_BYTES: Long = 64 * 1024
}

/** plugin.json, уже перевірений. */
public data class PluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val versionCode: Long,
    val contract: Int,
    val entry: String,
    val dex: String,
    val abis: List<String>,
    val audioExtensions: Set<String>,
    val videoExtensions: Set<String>,
    val mimeTypes: Set<String>,
    val license: String,
    val source: String,
    /** Шлях у архіві → SHA-256 (hex, малі літери). */
    val files: Map<String, String>,
    /** Шлях у архіві → розмір у байтах (точний, межа розпакування). */
    val sizes: Map<String, Long>,
) {
    public fun kindOf(fileName: String): MediaKind? {
        if (fileName.startsWith(".")) return null
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            in videoExtensions -> MediaKind.VIDEO
            in audioExtensions -> MediaKind.AUDIO
            else -> null
        }
    }

    /** Перша ABI плагіна, яку підтримує пристрій (у порядку пристрою); null — несумісний. */
    public fun abiFor(deviceAbis: List<String>): String? =
        if (abis.isEmpty()) "" else deviceAbis.firstOrNull { it in abis }

    /** Нативні файли для [abi] (`lib/<abi>/…`). */
    public fun nativeFiles(abi: String): List<String> = files.keys.filter { it.startsWith("lib/$abi/") && it.endsWith(".so") }

    public companion object {
        private val ID = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$")
        private val ENTRY = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+$")
        private val EXT = Regex("^[a-z0-9]{1,8}$")

        /** @throws PluginException з поясненням для людини. */
        public fun parse(text: String): PluginManifest {
            val root = try {
                Json.parse(text)
            } catch (e: IllegalArgumentException) {
                throw PluginException("plugin.json не читається: ${e.message}")
            } as? Map<*, *> ?: throw PluginException("plugin.json — не об'єкт")
            // Без керівних і форматних символів (переноси, RTL-перемикачі U+202E тощо): ці рядки
            // людина читає в діалозі підтвердження, вони не мають підміняти чи ховати текст.
            fun str(k: String, max: Int = 200): String = (root[k] as? String)?.let(::clean)?.trim()?.takeIf { it.isNotEmpty() && it.length <= max }
                ?: throw PluginException("plugin.json: немає «$k»")
            fun list(k: String): List<String> = when (val v = root[k]) {
                null -> emptyList()
                is List<*> -> v.map { (it as? String)?.trim() ?: throw PluginException("plugin.json: «$k» — лише рядки") }
                else -> throw PluginException("plugin.json: «$k» — має бути масив")
            }
            val id = str("id", 64)
            if (!ID.matches(id)) throw PluginException("plugin.json: id «$id» — як назва пакета (org.example.player)")
            val contract = (root["contract"] as? Long)?.toInt() ?: throw PluginException("plugin.json: немає «contract»")
            if (contract != PluginFormat.CONTRACT_VERSION) {
                throw PluginException("Плагін для контракту версії $contract, консоль підтримує ${PluginFormat.CONTRACT_VERSION}")
            }
            val entry = str("entry")
            if (!ENTRY.matches(entry)) throw PluginException("plugin.json: entry «$entry» — повна назва класу")
            val source = str("source", 500)
            if (!source.startsWith("https://")) throw PluginException("plugin.json: «source» — посилання https на джерельний код")
            val files = (root["files"] as? Map<*, *>)?.entries?.associate { (k, v) ->
                val path = k as String
                val hash = (v as? String)?.lowercase(Locale.ROOT) ?: throw PluginException("plugin.json: хеш «$path»")
                if (!Regex("^[0-9a-f]{64}$").matches(hash)) throw PluginException("plugin.json: хеш «$path» — SHA-256 hex")
                checkPath(path)
                path to hash
            } ?: throw PluginException("plugin.json: немає «files»")
            val sizes = (root["sizes"] as? Map<*, *>)?.entries?.associate { (k, v) ->
                val size = (v as? Long)?.takeIf { it in 0..PluginFormat.MAX_TOTAL_BYTES }
                    ?: throw PluginException("plugin.json: розмір «$k»")
                k as String to size
            } ?: throw PluginException("plugin.json: немає «sizes»")
            if (sizes.keys != files.keys) throw PluginException("plugin.json: «sizes» і «files» мають перелічувати ті самі файли")
            if (sizes.values.sum() > PluginFormat.MAX_TOTAL_BYTES) throw PluginException("плагін завеликий (понад ${PluginFormat.MAX_TOTAL_BYTES / 1024 / 1024} МБ)")
            val dex = str("dex")
            if (dex !in files) throw PluginException("plugin.json: dex «$dex» не в «files»")
            if (!dex.endsWith(".dex") && !dex.endsWith(".jar") && !dex.endsWith(".zip") && !dex.endsWith(".apk")) {
                throw PluginException("plugin.json: dex — .dex або .jar")
            }
            val audio = list("audioExtensions").map { it.removePrefix(".").lowercase(Locale.ROOT) }.toSet()
            val video = list("videoExtensions").map { it.removePrefix(".").lowercase(Locale.ROOT) }.toSet()
            (audio + video).forEach { if (!EXT.matches(it)) throw PluginException("plugin.json: розширення «$it»") }
            if (audio.isEmpty() && video.isEmpty()) throw PluginException("plugin.json: не оголошено жодного розширення")
            val abis = list("abi")
            abis.forEach { if (it !in KNOWN_ABIS) throw PluginException("plugin.json: невідома ABI «$it»") }
            return PluginManifest(
                id = id,
                name = str("name", 60),
                version = str("version", 40),
                versionCode = (root["versionCode"] as? Long) ?: throw PluginException("plugin.json: немає «versionCode»"),
                contract = contract,
                entry = entry,
                dex = dex,
                abis = abis,
                audioExtensions = audio,
                videoExtensions = video,
                mimeTypes = list("mimeTypes").toSet(),
                license = str("license", 100),
                source = source,
                files = files,
                sizes = sizes,
            )
        }

        /** Прибрати керівні (Cc), форматні (Cf: bidi, zero-width) символи й розділювачі рядків/абзаців. */
        public fun clean(text: String): String = text.filter { c ->
            when (Character.getType(c).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false
                else -> true
            }
        }

        private val KNOWN_ABIS = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

        /** Лише відносні шляхи без `..`, без службових імен архіву. */
        public fun checkPath(path: String) {
            val ok = path.isNotEmpty() && path.length <= 200 && !path.startsWith("/") && !path.contains('\\') &&
                path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                path.all { it.isLetterOrDigit() || it in "._-/+" } &&
                path != PluginFormat.MANIFEST && path != PluginFormat.SIGNATURE && path != PluginFormat.PUBLIC_KEY
            if (!ok) throw PluginException("недопустимий шлях у плагіні: «$path»")
        }
    }
}

public class PluginException(message: String) : Exception(message)

/**
 * Перевірений архів: маніфест, відбиток ключа, SHA-256 усього файлу.
 * Файли вже розпаковано й перевірено в тимчасовий [dir] (разом із plugin.json/sig/pub);
 * [PluginStore.install] переносить його, інакше — [discard].
 */
public class VerifiedPlugin(
    public val manifest: PluginManifest,
    public val fingerprint: String,
    public val archiveSha256: String,
    public val manifestBytes: ByteArray,
    public val signature: String,
    public val publicKey: String,
    public val dir: File,
) {
    public fun discard() {
        dir.deleteRecursively()
    }
}

/**
 * Перевірка архіву `.tplug` (docs/dev/media-plugins.md). Порядок важливий: жоден байт
 * поза малими межами не розпаковується до перевірки підпису (захист від zip-бомби).
 * 1. Центральний каталог ([ZipFile]): ≤ [PluginFormat.MAX_ENTRIES] записів, без дублікатів;
 * 2. `plugin.json` (≤ 64 КБ), `plugin.sig`, `plugin.pub` (≤ 2 КБ) читаються з обмеженням фактичних байтів;
 *    підпис ECDSA P-256/SHA-256 точних байтів `plugin.json` ключем із `plugin.pub`;
 * 3. маніфест коректний; зайвих записів немає; розміри в каталозі = `sizes`, сума ≤ 64 МБ,
 *    коефіцієнт стиснення ≤ [PluginFormat.MAX_COMPRESSION_RATIO];
 * 4. потокове розпакування в тимчасовий каталог із SHA-256 на льоту; більше байтів, ніж у `sizes`, — відмова.
 */
public object PluginArchive {
    /** [tempRoot] — каталог для тимчасових файлів (у застосунку — `cacheDir`). */
    public fun verify(archive: File, tempRoot: File): VerifiedPlugin {
        if (archive.length() > PluginFormat.MAX_TOTAL_BYTES + 1024 * 1024) throw PluginException("архів завеликий")
        val zip = try {
            ZipFile(archive)
        } catch (e: java.io.IOException) {
            throw PluginException("це не zip-архів плагіна")
        }
        zip.use { z ->
            val entries = LinkedHashMap<String, ZipEntry>()
            var count = 0
            for (e in z.entries()) {
                if (++count > PluginFormat.MAX_ENTRIES) throw PluginException("забагато файлів в архіві")
                if (e.isDirectory) continue
                if (entries.put(e.name, e) != null) throw PluginException("файл «${e.name}» у архіві двічі")
            }
            val manifestBytes = readSmall(z, entries[PluginFormat.MANIFEST], PluginFormat.MAX_MANIFEST_BYTES)
                ?: throw PluginException("в архіві немає plugin.json — це не плагін")
            val sigText = readSmall(z, entries[PluginFormat.SIGNATURE], PluginFormat.MAX_KEY_BYTES)?.toString(Charsets.US_ASCII)?.trim()
                ?: throw PluginException("плагін не підписаний (немає plugin.sig)")
            val keyText = readSmall(z, entries[PluginFormat.PUBLIC_KEY], PluginFormat.MAX_KEY_BYTES)?.toString(Charsets.US_ASCII)?.trim()
                ?: throw PluginException("немає ключа підпису (plugin.pub)")
            val key = publicKey(keyText)
            if (!verifySignature(key, manifestBytes, sigText)) throw PluginException("підпис plugin.json не збігається — архів змінено або пошкоджено")
            val manifest = PluginManifest.parse(manifestBytes.toString(Charsets.UTF_8))

            val extra = entries.keys - manifest.files.keys - setOf(PluginFormat.MANIFEST, PluginFormat.SIGNATURE, PluginFormat.PUBLIC_KEY)
            if (extra.isNotEmpty()) throw PluginException("в архіві зайві файли: ${extra.take(3).joinToString()}")
            for ((path, size) in manifest.sizes) {
                val e = entries[path] ?: throw PluginException("в архіві немає «$path»")
                if (e.size != size) throw PluginException("розмір «$path» не збігається з маніфестом")
                if (size > PluginFormat.RATIO_FREE_BYTES && size > PluginFormat.MAX_COMPRESSION_RATIO * maxOf(e.compressedSize, 1L)) {
                    throw PluginException("«$path» стиснуто підозріло сильно (схоже на zip-бомбу)")
                }
            }

            tempRoot.mkdirs()
            val dir = File(tempRoot, "plugin-verify-" + java.util.UUID.randomUUID())
            try {
                dir.mkdirs()
                for ((path, hash) in manifest.files) {
                    val f = File(dir, path)
                    if (!f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) throw PluginException("шлях поза каталогом: $path")
                    f.parentFile?.mkdirs()
                    if (extract(z, entries.getValue(path), f, manifest.sizes.getValue(path)) != hash) throw PluginException("хеш «$path» не збігається")
                }
                File(dir, PluginFormat.MANIFEST).writeBytes(manifestBytes)
                File(dir, PluginFormat.SIGNATURE).writeText(sigText)
                File(dir, PluginFormat.PUBLIC_KEY).writeText(keyText)
                return VerifiedPlugin(manifest, fingerprint(key), sha256(archive), manifestBytes, sigText, keyText, dir)
            } catch (t: Throwable) {
                dir.deleteRecursively()
                throw t
            }
        }
    }

    /** Прочитати запис не більше [max] фактичних байтів (заголовкам не віримо). */
    private fun readSmall(z: ZipFile, e: ZipEntry?, max: Int): ByteArray? {
        e ?: return null
        if (e.size > max) throw PluginException("«${e.name}» завеликий")
        val buf = ByteArray(max + 1)
        var n = 0
        z.getInputStream(e).use { s ->
            while (n < buf.size) {
                val r = s.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
        }
        if (n > max) throw PluginException("«${e.name}» завеликий")
        return buf.copyOf(n)
    }

    /** Потоково розпакувати не більше [size] байтів у [target]; повертає SHA-256. */
    private fun extract(z: ZipFile, e: ZipEntry, target: File, size: Long): String {
        val d = MessageDigest.getInstance("SHA-256")
        var total = 0L
        z.getInputStream(e).use { s ->
            target.outputStream().use { out ->
                val b = ByteArray(64 * 1024)
                while (true) {
                    val n = s.read(b)
                    if (n < 0) break
                    total += n
                    if (total > size) throw PluginException("«${e.name}» більший, ніж зазначено в маніфесті")
                    d.update(b, 0, n)
                    out.write(b, 0, n)
                }
            }
        }
        if (total != size) throw PluginException("розмір «${e.name}» не збігається з маніфестом")
        return hex(d.digest())
    }

    public fun publicKey(base64: String): PublicKey = try {
        val der = B64.decode(base64)
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    } catch (e: Exception) {
        throw PluginException("ключ підпису не читається (потрібен EC P-256)")
    }

    public fun verifySignature(key: PublicKey, data: ByteArray, signatureBase64: String): Boolean = try {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initVerify(key)
        s.update(data)
        s.verify(B64.decode(signatureBase64))
    } catch (_: Exception) {
        false
    }

    /** Відбиток ключа: SHA-256 від DER SubjectPublicKeyInfo, групи по 4 hex через пробіл. */
    public fun fingerprint(key: PublicKey): String = sha256(key.encoded).uppercase(Locale.ROOT).chunked(4).joinToString(" ")

    public fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    public fun sha256(file: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { s ->
            val b = ByteArray(64 * 1024)
            while (true) {
                val n = s.read(b)
                if (n < 0) break
                d.update(b, 0, n)
            }
        }
        return hex(d.digest())
    }

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}
