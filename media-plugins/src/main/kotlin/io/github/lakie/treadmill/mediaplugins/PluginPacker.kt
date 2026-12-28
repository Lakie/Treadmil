package io.github.lakie.treadmill.mediaplugins

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Збирання й підпис `.tplug` (для прикладу `media-plugin-sample`, тестів і стороннього репо).
 * Маніфест доповнюється розділами `files` (SHA-256) і `sizes` (байти) кожного файлу й підписується ECDSA P-256.
 */
public object PluginPacker {
    public fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    public fun privateKey(base64Pkcs8: String): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(B64.decode(base64Pkcs8)))

    /**
     * [fields] — поля plugin.json без `files` (рядки, числа, списки рядків).
     * [files] — шлях у архіві → вміст.
     */
    public fun pack(fields: Map<String, Any>, files: Map<String, ByteArray>, keys: KeyPair): ByteArray {
        val hashes = files.mapValues { PluginArchive.sha256(it.value) }
        val sizes = files.mapValues { it.value.size.toLong() }
        val manifest = toJson(fields + ("files" to hashes) + ("sizes" to sizes)).toByteArray(Charsets.UTF_8)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keys.private)
            update(manifest)
        }.sign()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun put(name: String, bytes: ByteArray) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
            put(PluginFormat.MANIFEST, manifest)
            put(PluginFormat.SIGNATURE, B64.encode(sig).toByteArray())
            put(PluginFormat.PUBLIC_KEY, B64.encode(keys.public.encoded).toByteArray())
            files.toSortedMap().forEach { (k, v) -> put(k, v) }
        }
        return out.toByteArray()
    }

    internal fun toJson(v: Any?): String = when (v) {
        null -> "null"
        is String -> buildString {
            append('"')
            for (c in v) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c == '\n' -> append("\\n")
                    c < ' ' -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
            }
            append('"')
        }
        is Number, is Boolean -> v.toString()
        is Map<*, *> -> v.entries.joinToString(",\n  ", "{\n  ", "\n}") { (k, x) -> toJson(k.toString()) + ": " + toJson(x) }
        is Iterable<*> -> v.joinToString(", ", "[", "]") { toJson(it) }
        else -> toJson(v.toString())
    }
}

/**
 * Командний рядок для збирання плагіна (Gradle-задача прикладу, CI стороннього репо):
 * `PackTool <out.tplug> <key.pkcs8.b64 | -> <поле=значення>… -- <шлях-в-архіві=файл>…`
 * Поля зі списками — через кому: `abi=armeabi-v7a,arm64-v8a`. Числові: `contract=1`, `versionCode=3`.
 * Ключ `-` — новий ключ на кожне збирання (лише для тестових збірок).
 */
public object PackTool {
    @JvmStatic
    public fun main(args: Array<String>) {
        require(args.size >= 3) { "PackTool <out> <key|-> поле=значення… -- шлях=файл…" }
        val out = File(args[0])
        val keys = if (args[1] == "-") {
            PluginPacker.newKeyPair()
        } else {
            val pkcs8 = File(args[1]).readText()
            val priv = PluginPacker.privateKey(pkcs8)
            val pub = File(args[1] + ".pub").readText()
            KeyPair(PluginArchive.publicKey(pub), priv)
        }
        val sep = args.indexOf("--")
        require(sep > 1) { "немає -- перед файлами" }
        val listFields = setOf("abi", "audioExtensions", "videoExtensions", "mimeTypes")
        val numFields = setOf("contract", "versionCode")
        val fields = LinkedHashMap<String, Any>()
        args.slice(2 until sep).forEach { a ->
            val k = a.substringBefore('=')
            val v = a.substringAfter('=')
            fields[k] = when (k) {
                in listFields -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                in numFields -> v.toLong()
                else -> v
            }
        }
        val files = args.drop(sep + 1).associate { a -> a.substringBefore('=') to File(a.substringAfter('=')).readBytes() }
        val bytes = PluginPacker.pack(fields, files, keys)
        out.parentFile?.mkdirs()
        out.writeBytes(bytes)
        // Самоперевірка тим самим кодом, що й консоль.
        val tmp = java.nio.file.Files.createTempDirectory("tplug").toFile()
        try {
            val v = PluginArchive.verify(out, tmp)
            println("${out.path}: ${v.manifest.id} ${v.manifest.version}, ключ ${v.fingerprint}")
        } finally {
            tmp.deleteRecursively()
        }
    }
}
