package io.github.lakie.treadmill.mediaplugins

import io.github.lakie.treadmill.usbmedia.PlayerStatus
import org.junit.jupiter.api.Disabled
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.Signature
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * QA (Ламайло): ворожі `.tplug` і колбеки плагіна (a6910ac, 055f3d4, fbe5aa8).
 *
 * Архіви будуються вручну (власний підпис маніфесту, латки байтів центрального каталогу), щоб
 * обійти пакувальник: дублікати імен, брехливі розміри, конфлікти «файл/тека», підпис до розпакування.
 *
 * Тести з `@Disabled("BUG-…")` падають на e57be88; опис і кроки — у звіті QA.
 */
class QaPluginsTest {
    private val dir: File = Files.createTempDirectory("qa-plugins").toFile()
    private val work = File(dir, "work")
    private val keys: KeyPair = PluginPacker.newKeyPair()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun fields(vararg extra: Pair<String, Any>) = linkedMapOf<String, Any>(
        "id" to "org.example.qa", "name" to "QA", "version" to "1.0", "versionCode" to 1L, "contract" to 1L,
        "entry" to "org.example.qa.Engine", "dex" to "classes.dex", "abi" to listOf("armeabi-v7a"),
        "videoExtensions" to listOf("avi"), "audioExtensions" to listOf("wma"),
        "license" to "MIT", "source" to "https://example.org/qa",
    ).apply { putAll(extra) }

    private val files = mapOf("classes.dex" to "dex!".toByteArray(), "LICENSE" to "MIT".toByteArray())

    private fun verify(bytes: ByteArray): VerifiedPlugin {
        val f = File.createTempFile("arc", ".tplug", dir)
        f.writeBytes(bytes)
        return PluginArchive.verify(f, work)
    }

    /** Підписаний маніфест з довільними `files`/`sizes` (без пакувальника). */
    private fun manifest(hashes: Map<String, String>, sizes: Map<String, Long>, k: KeyPair = keys): Pair<ByteArray, ByteArray> {
        val m = PluginPacker.toJson(fields() + ("files" to hashes) + ("sizes" to sizes)).toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(k.private)
            update(m)
        }.sign()
        return m to sig
    }

    /** Zip з записами в заданому порядку; [stored] — без стиснення. */
    private fun zip(entries: List<Pair<String, ByteArray>>, stored: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in entries) {
                val e = ZipEntry(n)
                if (stored) {
                    e.method = ZipEntry.STORED
                    e.size = b.size.toLong()
                    e.compressedSize = b.size.toLong()
                    e.crc = java.util.zip.CRC32().apply { update(b) }.value
                }
                z.putNextEntry(e)
                z.write(b)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun signedEntries(m: Pair<ByteArray, ByteArray>, k: KeyPair = keys) = listOf(
        PluginFormat.MANIFEST to m.first,
        PluginFormat.SIGNATURE to B64.encode(m.second).toByteArray(),
        PluginFormat.PUBLIC_KEY to B64.encode(k.public.encoded).toByteArray(),
    )

    private fun replaceAll(bytes: ByteArray, from: String, to: String): ByteArray {
        val a = from.toByteArray()
        val b = to.toByteArray()
        require(a.size == b.size)
        val out = bytes.copyOf()
        var i = 0
        while (i <= out.size - a.size) {
            if ((a.indices).all { out[i + it] == a[it] }) {
                b.copyInto(out, i)
                i += a.size
            } else {
                i++
            }
        }
        return out
    }

    /** Переписати «розпакований розмір» запису в центральному каталозі. */
    private fun patchCentralSize(bytes: ByteArray, name: String, size: Int): ByteArray {
        val out = bytes.copyOf()
        val n = name.toByteArray()
        var o = 0
        while (o < out.size - 46) {
            if (out[o] == 0x50.toByte() && out[o + 1] == 0x4b.toByte() && out[o + 2] == 1.toByte() && out[o + 3] == 2.toByte()) {
                val len = (out[o + 28].toInt() and 0xff) or ((out[o + 29].toInt() and 0xff) shl 8)
                if (len == n.size && n.indices.all { out[o + 46 + it] == n[it] }) {
                    for (i in 0..3) out[o + 24 + i] = (size ushr (8 * i)).toByte()
                    return out
                }
            }
            o++
        }
        error("немає $name у центральному каталозі")
    }

    // ---------------------------------------------------------------------------------------------

    @Test
    fun `duplicate entry names in the central directory are rejected - a second plugin json or file cannot be smuggled in`() {
        val good = PluginPacker.pack(fields(), files, keys)
        val evilManifest = String(good.let { java.util.zip.ZipInputStream(it.inputStream()).use { z -> z.nextEntry; z.readBytes() } }).replace("\"QA\"", "\"QX\"")
        for ((fake, real, payload) in listOf(
            Triple("plugin.jsoX", "plugin.json", evilManifest.toByteArray()),
            Triple("classes.deX", "classes.dex", "evil".toByteArray()),
            Triple("LICENSX", "LICENSE", "evil".toByteArray()),
        )) {
            val withExtra = java.util.zip.ZipInputStream(good.inputStream()).use { zin ->
                val list = ArrayList<Pair<String, ByteArray>>()
                while (true) {
                    val e = zin.nextEntry ?: break
                    list += e.name to zin.readBytes()
                }
                list
            }
            for (order in listOf(withExtra + (fake to payload), listOf(fake to payload) + withExtra)) {
                val dup = replaceAll(zip(order, stored = true), fake, real)
                val e = assertFailsWith<Exception>("дублікат $real") { verify(dup) }
                assertIs<PluginException>(e, "$real: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        assertTrue(work.listFiles().orEmpty().isEmpty(), "нічого не розпаковано")
    }

    @Test
    fun `bad signature - nothing is unpacked, the temporary root is not even created`() {
        val zeros = ByteArray(8 * 1024 * 1024)
        val m = manifest(mapOf("classes.dex" to PluginArchive.sha256(zeros)), mapOf("classes.dex" to zeros.size.toLong()))
        val otherSig = manifest(mapOf("classes.dex" to "0".repeat(64)), mapOf("classes.dex" to 1L)).second
        val bytes = zip(listOf(PluginFormat.MANIFEST to m.first, PluginFormat.SIGNATURE to B64.encode(otherSig).toByteArray(), PluginFormat.PUBLIC_KEY to B64.encode(keys.public.encoded).toByteArray(), "classes.dex" to zeros))
        val e = assertFailsWith<PluginException> { verify(bytes) }
        assertTrue("підпис" in e.message!!, e.message)
        assertFalse(work.exists(), "до перевірки підпису тимчасовий каталог не створюється")
    }

    @Test
    fun `an entry that inflates to more than its central directory size and the signed sizes is cut off`() {
        val real = ByteArray(200_000) { (it % 7).toByte() }
        val small = real.copyOf(1000)
        // Маніфест підписано для 1000 байтів, центральний каталог переписано на 1000, а дані — 200 000.
        val m = manifest(mapOf("classes.dex" to PluginArchive.sha256(small)), mapOf("classes.dex" to 1000L))
        val bytes = patchCentralSize(zip(signedEntries(m) + ("classes.dex" to real)), "classes.dex", 1000)
        val e = assertFailsWith<Exception> { verify(bytes) }
        assertIs<PluginException>(e, "${e.javaClass.simpleName}: ${e.message}")
        assertTrue(work.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `an entry that inflates to less than declared is rejected too`() {
        val data = ByteArray(5000) { 1 }
        val m = manifest(mapOf("classes.dex" to PluginArchive.sha256(data)), mapOf("classes.dex" to 6000L))
        val bytes = patchCentralSize(zip(signedEntries(m) + ("classes.dex" to data)), "classes.dex", 6000)
        assertFailsWith<PluginException> { verify(bytes) }
    }

    @Test
    fun `paths that collide as a file and a directory fail cleanly, without leftovers`() {
        val fl = mapOf("classes.dex" to "d".toByteArray(), "lib" to "x".toByteArray(), "lib/armeabi-v7a/libq.so" to "so".toByteArray())
        val e = assertFailsWith<Exception> { verify(PluginPacker.pack(fields(), fl, keys)) }
        assertTrue(e is PluginException || e is java.io.IOException, "${e.javaClass}: ${e.message}")
        assertTrue(work.listFiles().orEmpty().isEmpty(), "тимчасовий каталог прибрано")
    }

    @Test
    fun `hostile paths are rejected by the manifest rules`() {
        for (p in listOf("", "/abs", "a//b", "./a", "a/./b", "a/../b", "..", "a\\b", "a b", "a:b", "C:/x", "a/", "plugin.json", "plugin.sig", "plugin.pub", "x".repeat(201), "a\u0000b", "lib/%2e%2e/x")) {
            assertFailsWith<PluginException>("«$p»") { PluginManifest.checkPath(p) }
        }
        for (p in listOf("classes.dex", "lib/arm64-v8a/libx.so", "LICENSE", "a-b_c+d.txt")) PluginManifest.checkPath(p)
    }

    @Test
    fun `sizes that disagree with files, negative or too big sizes are rejected`() {
        val h = PluginArchive.sha256("x".toByteArray())
        for (sizes in listOf(mapOf<String, Long>(), mapOf("classes.dex" to 1L, "other" to 1L), mapOf("classes.dex" to -1L), mapOf("classes.dex" to PluginFormat.MAX_TOTAL_BYTES + 1))) {
            val m = manifest(mapOf("classes.dex" to h), sizes)
            assertFailsWith<PluginException>("$sizes") { PluginManifest.parse(m.first.toString(Charsets.UTF_8)) }
        }
        // Сума понад межу.
        val many = (1..3).associate { "f$it.bin" to h }
        val big = (1..3).associate { "f$it.bin" to PluginFormat.MAX_TOTAL_BYTES / 2 }
        val text = PluginPacker.toJson(fields("dex" to "f1.bin") + ("files" to many) + ("sizes" to big))
        assertFailsWith<PluginException> { PluginManifest.parse(text) }
    }

    @Test
    fun `a re-signed archive with the attacker key is a new key - an update of an installed plugin is refused`() {
        val store = PluginStore(File(dir, "plugins"), object : StringStore {
            val m = HashMap<String, String>()
            override fun get(key: String) = m[key]
            override fun put(key: String, value: String?) {
                if (value == null) m.remove(key) else m[key] = value
            }
            override fun keys(): Set<String> = m.keys.toSet()
        })
        store.install(verify(PluginPacker.pack(fields(), files, keys)), listOf("armeabi-v7a"))
        val attacker = PluginPacker.newKeyPair()
        val evil = verify(PluginPacker.pack(fields("versionCode" to 99L), files + ("classes.dex" to "evil".toByteArray()), attacker))
        assertIs<PluginStore.InstallCheck.Rejected>(store.check(evil, listOf("armeabi-v7a")))
        assertFailsWith<PluginException> { store.install(evil, listOf("armeabi-v7a")) }
        assertEquals("dex!", File(store.get("org.example.qa")!!.dir, "classes.dex").readText(), "встановлений плагін не змінено")
    }

    @Test
    fun `too many entries counting directories, and a too large archive are refused before reading`() {
        val entries = (0..PluginFormat.MAX_ENTRIES).map { "d$it/" to ByteArray(0) }
        assertFailsWith<PluginException> { verify(zip(entries)) }
        val f = File(dir, "big.tplug")
        java.io.RandomAccessFile(f, "rw").use { it.setLength(PluginFormat.MAX_TOTAL_BYTES + 2 * 1024 * 1024) }
        assertTrue("завеликий" in assertFailsWith<PluginException> { PluginArchive.verify(f, work) }.message!!)
        assertFailsWith<PluginException> { verify("not a zip".toByteArray()) }
    }

    // ---- Колбеки

    @Test
    fun `CallbackRate - the same state repeats only after a command, one error per state change`() {
        val r = CallbackRate()
        assertTrue(r.allowState(PluginFormat.STATE_PLAYING))
        assertFalse(r.allowState(PluginFormat.STATE_PLAYING))
        r.commandSent()
        assertTrue(r.allowState(PluginFormat.STATE_PLAYING))
        assertTrue(r.allowError())
        assertEquals(0, (1..100).count { r.allowError() })
        // Термінальні стани проходять навіть після вичерпаної загальної межі.
        repeat(500) { r.allow(10_000, progress = false) }
        assertTrue(r.allowState(PluginFormat.STATE_COMPLETED))
    }

    @Test
    @Disabled("BUG-30: зміни стану поза будь-якою межею частоти — злива PLAYING/PAUSED по черзі проходить повністю")
    fun `BUG-30 alternating states from a hostile plugin are bounded like the other callbacks`() {
        val r = CallbackRate()
        val passed = (0 until 10_000).count { r.allowState(if (it % 2 == 0) PluginFormat.STATE_PLAYING else PluginFormat.STATE_PAUSED) }
        assertTrue(passed <= 100, "за мить пройшло $passed колбеків onState → $passed main.post + report()")
    }

    @Test
    fun `session - after an error or death nothing changes the state, progress does not extend the prepare deadline`() {
        var now = 0L
        val s = PluginSessionState("QA", { now })
        s.opened("a.avi")
        repeat(20) {
            now += 1_000
            s.onProgress(it * 1000L, 60_000)
            s.check()
        }
        assertEquals(PlayerStatus.ERROR, s.state.status, "прогрес без READY не продовжує дедлайн підготовки")
        assertTrue(s.pluginFault)
        s.onState(PluginFormat.STATE_PLAYING)
        s.died()
        s.onError("x")
        assertEquals(PlayerStatus.ERROR, s.state.status)
        assertFalse(s.reachedPlaying)
    }

    @Test
    @Disabled("BUG-31: повернення в PREPARING після PLAYING (буферизація) не має сторожа — завислий плагін не виявляється")
    fun `BUG-31 a plugin that goes back to PREPARING and hangs is detected by the watchdog`() {
        var now = 0L
        val s = PluginSessionState("QA", { now })
        s.opened("a.avi")
        s.onState(PluginFormat.STATE_READY)
        s.onState(PluginFormat.STATE_PLAYING)
        s.onProgress(1_000, 60_000)
        s.onState(PluginFormat.STATE_PREPARING)
        repeat(120) {
            now += 1_000
            s.check()
        }
        assertEquals(PlayerStatus.ERROR, s.state.status, "через 2 хв у PREPARING без жодного колбека: ${s.state}")
    }
}
