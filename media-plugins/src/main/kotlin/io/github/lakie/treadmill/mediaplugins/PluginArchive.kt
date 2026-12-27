package io.github.lakie.treadmill.mediaplugins

import io.github.lakie.treadmill.usbmedia.MediaKind
import java.io.File
import java.io.InputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.zip.ZipInputStream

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
    public const val MAX_TOTAL_BYTES: Long = 256L * 1024 * 1024
    public const val MAX_MANIFEST_BYTES: Int = 64 * 1024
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
            fun str(k: String, max: Int = 200): String = (root[k] as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= max }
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
            )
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

/** Перевірений архів: маніфест, відбиток ключа, SHA-256 усього файлу, вміст файлів. */
public class VerifiedPlugin(
    public val manifest: PluginManifest,
    public val fingerprint: String,
    public val archiveSha256: String,
    public val manifestBytes: ByteArray,
    public val signature: String,
    public val publicKey: String,
    internal val contents: Map<String, ByteArray>,
) {
    /** Розпакувати файли в [dir] (каталог має бути порожній). */
    public fun extractTo(dir: File) {
        dir.mkdirs()
        for ((path, bytes) in contents) {
            val f = File(dir, path)
            if (!f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) throw PluginException("шлях поза каталогом: $path")
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        File(dir, PluginFormat.MANIFEST).writeBytes(manifestBytes)
        File(dir, PluginFormat.SIGNATURE).writeText(signature)
        File(dir, PluginFormat.PUBLIC_KEY).writeText(publicKey)
    }
}

/**
 * Перевірка архіву `.tplug` (docs/dev/media-plugins.md):
 * 1. zip без `..`, абсолютних шляхів, дублікатів; не більше [PluginFormat.MAX_ENTRIES] і [PluginFormat.MAX_TOTAL_BYTES];
 * 2. `plugin.sig` — підпис ECDSA P-256/SHA-256 точних байтів `plugin.json` ключем із `plugin.pub`;
 * 3. кожен файл з `files` є і має той SHA-256, зайвих файлів немає;
 * 4. маніфест коректний (версія контракту, entry, ABI, ліцензія, джерело https).
 */
public object PluginArchive {
    public fun verify(input: InputStream): VerifiedPlugin {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = java.security.DigestInputStream(input, digest)
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(stream).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name
                if (name in entries) throw PluginException("файл «$name» у архіві двічі")
                if (entries.size >= PluginFormat.MAX_ENTRIES) throw PluginException("забагато файлів в архіві")
                if (name != PluginFormat.MANIFEST && name != PluginFormat.SIGNATURE && name != PluginFormat.PUBLIC_KEY) {
                    PluginManifest.checkPath(name)
                }
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val n = zip.read(chunk)
                    if (n < 0) break
                    total += n
                    if (total > PluginFormat.MAX_TOTAL_BYTES) throw PluginException("архів завеликий")
                    buf.write(chunk, 0, n)
                }
                entries[name] = buf.toByteArray()
            }
            // Дочитати хвіст zip (центральний каталог), щоб хеш був від усього файлу.
            val sink = ByteArray(8192)
            while (stream.read(sink) >= 0) Unit
        }
        val archiveSha = hex(digest.digest())
        val manifestBytes = entries.remove(PluginFormat.MANIFEST) ?: throw PluginException("в архіві немає plugin.json — це не плагін")
        if (manifestBytes.size > PluginFormat.MAX_MANIFEST_BYTES) throw PluginException("plugin.json завеликий")
        val sigText = entries.remove(PluginFormat.SIGNATURE)?.toString(Charsets.US_ASCII)?.trim() ?: throw PluginException("плагін не підписаний (немає plugin.sig)")
        val keyText = entries.remove(PluginFormat.PUBLIC_KEY)?.toString(Charsets.US_ASCII)?.trim() ?: throw PluginException("немає ключа підпису (plugin.pub)")
        val key = publicKey(keyText)
        if (!verifySignature(key, manifestBytes, sigText)) throw PluginException("підпис plugin.json не збігається — архів змінено або пошкоджено")
        val manifest = PluginManifest.parse(manifestBytes.toString(Charsets.UTF_8))
        for ((path, hash) in manifest.files) {
            val bytes = entries[path] ?: throw PluginException("в архіві немає «$path»")
            if (sha256(bytes) != hash) throw PluginException("хеш «$path» не збігається")
        }
        val extra = entries.keys - manifest.files.keys
        if (extra.isNotEmpty()) throw PluginException("в архіві зайві файли: ${extra.take(3).joinToString()}")
        return VerifiedPlugin(manifest, fingerprint(key), archiveSha, manifestBytes, sigText, keyText, entries)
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
