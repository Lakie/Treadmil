package io.github.lakie.treadmill.mediaplugins

import io.github.lakie.treadmill.usbmedia.MediaKind
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaPluginsTest {
    private val dir: File = Files.createTempDirectory("plugins").toFile()
    private val keys: KeyPair = PluginPacker.newKeyPair()
    private val arm = listOf("armeabi-v7a", "armeabi")

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun fields(vararg extra: Pair<String, Any>) = linkedMapOf<String, Any>(
        "id" to "org.example.vlc", "name" to "VLC", "version" to "1.0", "versionCode" to 1L, "contract" to 1L,
        "entry" to "org.example.vlc.Engine", "dex" to "classes.dex", "abi" to listOf("armeabi-v7a"),
        "videoExtensions" to listOf("avi", "mkv"), "audioExtensions" to listOf("wma"),
        "license" to "GPL-3.0-or-later", "source" to "https://github.com/example/vlc-plugin",
    ).apply { putAll(extra) }

    private val files = mapOf("classes.dex" to "dex!".toByteArray(), "lib/armeabi-v7a/libvlc.so" to "so".toByteArray(), "LICENSE" to "GPL".toByteArray())

    private fun pack(f: Map<String, Any> = fields(), fl: Map<String, ByteArray> = files, k: KeyPair = keys) = PluginPacker.pack(f, fl, k)

    /** Переписати один запис архіву (атака/пошкодження). */
    private fun rewrite(archive: ByteArray, change: (String, ByteArray) -> ByteArray?, add: Map<String, ByteArray> = emptyMap()): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            ZipInputStream(archive.inputStream()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val b = change(e.name, zin.readBytes()) ?: continue
                    z.putNextEntry(ZipEntry(e.name))
                    z.write(b)
                    z.closeEntry()
                }
            }
            add.forEach { (n, b) ->
                z.putNextEntry(ZipEntry(n))
                z.write(b)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private val work: File = File(dir, "work")

    private fun verify(archive: ByteArray): VerifiedPlugin {
        val f = File.createTempFile("arc", ".tplug", dir)
        f.writeBytes(archive)
        return PluginArchive.verify(f, work)
    }

    private fun mem(): StringStore = object : StringStore {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String?) {
            if (value == null) m.remove(key) else m[key] = value
        }
        override fun keys(): Set<String> = m.keys.toSet()
    }

    @Test
    fun validArchiveVerifies() {
        val v = verify(pack())
        assertEquals("org.example.vlc", v.manifest.id)
        assertEquals(MediaKind.VIDEO, v.manifest.kindOf("Film.AVI"))
        assertEquals(MediaKind.AUDIO, v.manifest.kindOf("a.wma"))
        assertNull(v.manifest.kindOf("a.mp3"))
        assertEquals(PluginArchive.fingerprint(keys.public), v.fingerprint)
        assertEquals(64, v.archiveSha256.length)
        assertEquals("armeabi-v7a", v.manifest.abiFor(arm))
        assertNull(v.manifest.abiFor(listOf("x86")))
        assertEquals(listOf("lib/armeabi-v7a/libvlc.so"), v.manifest.nativeFiles("armeabi-v7a"))
    }

    @Test
    fun tamperingIsDetected() {
        val good = pack()
        // Змінений файл — хеш не збігається.
        assertTrue("хеш" in assertFailsWith<PluginException> { verify(rewrite(good, { n, b -> if (n == "classes.dex") "evil".toByteArray() else b })) }.message!!)
        // Змінений маніфест — підпис не збігається.
        assertTrue("підпис" in assertFailsWith<PluginException> {
            verify(rewrite(good, { n, b -> if (n == "plugin.json") b.toString(Charsets.UTF_8).replace("VLC", "VLX").toByteArray() else b }))
        }.message!!)
        // Чужий ключ при тому самому підписі.
        val other = PluginPacker.newKeyPair()
        assertFailsWith<PluginException> {
            verify(rewrite(good, { n, b -> if (n == "plugin.pub") B64.encode(other.public.encoded).toByteArray() else b }))
        }
        // Зайвий файл, без підпису, без маніфесту.
        assertTrue("зайві" in assertFailsWith<PluginException> { verify(rewrite(good, { _, b -> b }, mapOf("extra.bin" to byteArrayOf(1)))) }.message!!)
        assertFailsWith<PluginException> { verify(rewrite(good, { n, b -> if (n == "plugin.sig") null else b })) }
        assertFailsWith<PluginException> { verify(rewrite(good, { n, b -> if (n == "plugin.json") null else b })) }
        // Шляхи з .. і абсолютні.
        assertFailsWith<PluginException> { verify(rewrite(good, { _, b -> b }, mapOf("../evil.so" to byteArrayOf(1)))) }
        assertFailsWith<PluginException> { PluginManifest.checkPath("/system/lib/x.so") }
        assertFailsWith<PluginException> { PluginManifest.checkPath("lib/../../x") }
    }

    @Test
    fun zipBombIsRejectedWithoutInflating() {
        // 50 МБ нулів стискаються до ~50 КБ: коефіцієнт понад 1000×.
        val zeros = ByteArray(50 * 1024 * 1024)
        val bombs = listOf(
            // Підписаний файл із правильними хешем і розміром — зупиняє лише межа стиснення.
            pack(fl = files + ("lib/armeabi-v7a/libbomb.so" to zeros)) to "стиснуто",
            // Бомба замість plugin.json — до перевірки підпису.
            rewrite(pack(), { n, b -> if (n == "plugin.json") zeros else b }) to "завеликий",
            // Бомба як зайвий файл — не розпаковується взагалі.
            rewrite(pack(), { _, b -> b }, mapOf("lib/armeabi-v7a/libx.so" to zeros)) to "зайві",
        ).map { (bytes, why) ->
            assertTrue(bytes.size < 200 * 1024, "архів ${bytes.size} Б")
            File.createTempFile("bomb", ".tplug", dir).apply { writeBytes(bytes) } to why
        }
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        for ((file, why) in bombs) {
            val before = mx.currentThreadAllocatedBytes
            val e = assertFailsWith<PluginException> { PluginArchive.verify(file, work) }
            val allocated = mx.currentThreadAllocatedBytes - before
            assertTrue(why in e.message!!, e.message)
            assertTrue(allocated < 8L * 1024 * 1024, "виділено ${allocated / 1024} КБ")
        }
        // Від відхилених архівів не лишається тимчасових файлів.
        assertTrue(work.listFiles().orEmpty().isEmpty())
        // Файл, довший, ніж оголошено в маніфесті, — відмова.
        assertTrue("розмір" in assertFailsWith<PluginException> { verify(rewrite(pack(), { n, b -> if (n == "classes.dex") "dex!!!".toByteArray() else b })) }.message!!)
    }

    @Test
    fun callbackRateIsLimited() {
        val r = CallbackRate()
        assertTrue(r.allow(0, progress = true))
        assertFalse(r.allow(100, progress = true))
        assertTrue(r.allow(100, progress = false))
        assertTrue(r.allow(250, progress = true))
        // Злива метаданих: не більше 50 за ковзну секунду.
        val passed = (0 until 10_000).count { r.allow(1_300 + it / 100L, progress = false) }
        assertEquals(50, passed)
        assertTrue(r.allow(2_400, progress = true))
    }

    @Test
    fun stateFloodIsCoalescedAndTheLastStateIsDelivered() {
        val r = CallbackRate()
        // Злива PLAYING/PAUSED за 100 мс: ≤ 10 за секунду.
        var last = -1
        val passed = (0..10_000).count { i ->
            last = if (i % 2 == 0) PluginFormat.STATE_PLAYING else PluginFormat.STATE_PAUSED
            r.allowState(last, nowMs = i / 100L)
        }
        assertEquals(10, passed)
        // Останній стан не губиться: поки вікно повне — чекає, потім доставляється один раз.
        assertNull(r.takePending(500))
        assertEquals(last, r.takePending(1_000))
        assertNull(r.takePending(1_001))
        // Ковзне вікно: 10 станів наприкінці секунди не дають ще 10 на початку наступної.
        val r2 = CallbackRate()
        repeat(10) { assertTrue(r2.allowState(it, nowMs = 990)) }
        assertFalse(r2.allowState(PluginFormat.STATE_COMPLETED, nowMs = 1_010))
        assertEquals(PluginFormat.STATE_COMPLETED, r2.takePending(1_990))
    }

    @Test
    fun stateAndErrorBypassTheRateLimit() {
        val r = CallbackRate()
        // Загальна межа вичерпана зливою прогресу/метаданих…
        repeat(1_000) { r.allow(5_000, progress = false) }
        assertFalse(r.allow(5_000, progress = false))
        // …а зміни стану й помилка все одно проходять, тож сеанс не зависає.
        assertTrue(r.allowState(PluginFormat.STATE_PLAYING))
        assertTrue(r.allowState(PluginFormat.STATE_COMPLETED))
        // Злива того самого стану — лише один.
        assertEquals(0, (0 until 1_000).count { r.allowState(PluginFormat.STATE_COMPLETED) })
        assertTrue(r.allowError())
        assertFalse(r.allowError())
        // Новий стан дозволяє нову помилку.
        assertTrue(r.allowState(PluginFormat.STATE_ERROR))
        assertTrue(r.allowError())
        // Відповідь на команду тим самим станом не губиться (інакше хибний таймаут команди).
        r.commandSent()
        assertTrue(r.allowState(PluginFormat.STATE_ERROR))
    }

    @Test
    fun manifestTextIsCleanedForTheConfirmDialog() {
        val v = verify(pack(fields("name" to "VLC\u202Egnp.exe\nОфіційний", "license" to "GPL\u200F-3.0\r")))
        assertEquals("VLCgnp.exeОфіційний", v.manifest.name)
        assertEquals("GPL-3.0", v.manifest.license)
        assertFailsWith<PluginException> { verify(pack(fields("name" to "\u202E\u2066"))) }
    }

    @Test
    fun manifestRules() {
        assertTrue("контракту" in assertFailsWith<PluginException> { verify(pack(fields("contract" to 2L))) }.message!!)
        assertFailsWith<PluginException> { verify(pack(fields("source" to "http://x"))) }
        assertFailsWith<PluginException> { verify(pack(fields("id" to "Bad Id"))) }
        assertFailsWith<PluginException> { verify(pack(fields("dex" to "missing.dex"))) }
        assertFailsWith<PluginException> { verify(pack(fields("abi" to listOf("mips")))) }
        assertFailsWith<PluginException> { verify(pack(fields("videoExtensions" to emptyList<String>(), "audioExtensions" to emptyList<String>()))) }
        assertFailsWith<PluginException> { PluginManifest.parse("""{"id":"a.b","id":"c.d"}""") }
    }

    @Test
    fun installTofuAndUpdates() {
        val store = PluginStore(File(dir, "plugins"), mem())
        val v1 = verify(pack())
        assertIs<PluginStore.InstallCheck.New>(store.check(v1, arm))
        assertIs<PluginStore.InstallCheck.Rejected>(store.check(v1, listOf("x86")))
        val installed = store.install(v1, arm)
        assertTrue(File(installed.dir, "classes.dex").isFile)
        assertTrue(File(installed.dir, "lib/armeabi-v7a/libvlc.so").isFile)
        assertNull(store.verifyFiles(installed))
        // Оновлення тим самим ключем — так, іншим — ні, старішою версією — ні.
        val v2 = verify(pack(fields("version" to "1.1", "versionCode" to 2L)))
        assertIs<PluginStore.InstallCheck.Update>(store.check(v2, arm))
        val foreign = verify(pack(fields("version" to "6.6", "versionCode" to 66L), k = PluginPacker.newKeyPair()))
        val rej = store.check(foreign, arm)
        assertIs<PluginStore.InstallCheck.Rejected>(rej)
        assertTrue("іншим ключем" in rej.reason)
        assertFailsWith<PluginException> { store.install(foreign, arm) }
        store.install(v2, arm)
        assertEquals("1.1", store.get("org.example.vlc")!!.manifest.version)
        assertIs<PluginStore.InstallCheck.Rejected>(store.check(v1, arm), "даунгрейд")
        // Видалення без «забути ключ» лишає TOFU: чужий ключ однаково не пройде.
        store.uninstall("org.example.vlc")
        assertNull(store.get("org.example.vlc"))
        assertIs<PluginStore.InstallCheck.Rejected>(store.check(foreign, arm))
        store.uninstall("org.example.vlc", forgetKey = true)
        assertIs<PluginStore.InstallCheck.New>(store.check(foreign, arm))
    }

    @Test
    fun filesAreRecheckedBeforeEachLoad() {
        val store = PluginStore(File(dir, "plugins"), mem())
        val p = store.install(verify(pack()), arm)
        File(p.dir, "classes.dex").writeText("підмінено")
        assertEquals("файл classes.dex змінено", store.verifyFiles(p))
        File(p.dir, "classes.dex").writeText("dex!")
        assertNull(store.verifyFiles(p))
        File(p.dir, "lib/armeabi-v7a/libvlc.so").delete()
        assertNotNull(store.verifyFiles(p))
    }

    @Test
    fun threeFailuresInARowDisable() {
        val store = PluginStore(File(dir, "plugins"), mem())
        store.install(verify(pack()), arm)
        assertFalse(store.recordFailure("org.example.vlc"))
        assertFalse(store.recordFailure("org.example.vlc"))
        store.recordSuccess("org.example.vlc")
        assertFalse(store.recordFailure("org.example.vlc"))
        assertFalse(store.recordFailure("org.example.vlc"))
        assertTrue(store.recordFailure("org.example.vlc"))
        val p = store.get("org.example.vlc")!!
        assertFalse(p.enabled)
        assertTrue(p.disabledReason!!.contains("3 збоїв"))
        assertIs<EngineChoice.Unsupported>(EngineChooser.choose("a.avi", store.list()))
        store.setEnabled("org.example.vlc", true)
        assertTrue(store.get("org.example.vlc")!!.enabled)
        assertEquals(0, store.get("org.example.vlc")!!.failures)
    }

    @Test
    fun engineChoice() {
        val store = PluginStore(File(dir, "plugins"), mem())
        val p = store.install(verify(pack()), arm)
        val list = store.list()
        assertEquals(EngineChoice.Builtin, EngineChooser.choose("a.mp4", list))
        assertEquals(EngineChoice.Builtin, EngineChooser.choose("a.mkv", list), "вбудований за замовчуванням")
        assertEquals(EngineChoice.Plugin(p), EngineChooser.choose("a.mkv", list, builtinFailed = true))
        assertEquals(EngineChoice.Plugin(p), EngineChooser.choose("a.mkv", list, priorityId = "org.example.vlc"))
        assertEquals(EngineChoice.Plugin(p), EngineChooser.choose("a.avi", list))
        assertIs<EngineChoice.Unsupported>(EngineChooser.choose("a.avi", list, exclude = setOf("org.example.vlc")))
        assertIs<EngineChoice.Unsupported>(EngineChooser.choose("a.mp4", list, builtinFailed = true))
        assertIs<EngineChoice.Unsupported>(EngineChooser.choose("a.wmv", emptyList()))
        assertEquals(MediaKind.VIDEO, EngineChooser.kindOf("a.avi", list))
        assertNull(EngineChooser.kindOf("a.avi", emptyList()))
        store.setPriority("MKV", "org.example.vlc")
        assertEquals("org.example.vlc", store.priority("mkv"))
        store.uninstall("org.example.vlc")
        assertNull(store.priority("mkv"), "видалення прибирає пріоритети")
    }

    @Test
    fun pluginDeathAndTimeouts() {
        var now = 0L
        val s = PluginSessionState("VLC", { now })
        s.opened("film.avi")
        now = 10_000
        assertFalse(s.check())
        s.onState(PluginFormat.STATE_READY)
        s.commandSent()
        s.onState(PluginFormat.STATE_PLAYING)
        assertTrue(s.reachedPlaying)
        now = 15_000
        s.onProgress(5_000, 60_000)
        now = 24_000
        assertFalse(s.check())
        now = 25_000
        assertTrue(s.check(), "10 с без прогресу")
        assertTrue(s.pluginFault)
        assertTrue(s.state.error!!.contains("не відповідає"))

        val d = PluginSessionState("VLC", { now })
        d.opened("a.avi")
        d.onState(PluginFormat.STATE_PLAYING)
        d.died()
        assertEquals(PlayerStatus.ERROR, d.state.status)
        assertTrue(d.state.error!!.contains("припинив роботу"))
        assertTrue(d.pluginFault)
        d.onState(PluginFormat.STATE_PLAYING)
        assertEquals(PlayerStatus.ERROR, d.state.status, "після смерті не оживає")

        val prep = PluginSessionState("VLC", { now })
        prep.opened("a.avi")
        now += 15_000
        assertTrue(prep.check())
        assertTrue(prep.state.error!!.contains("не відкрив файл"))

        val cmd = PluginSessionState("VLC", { now })
        cmd.opened("a.avi")
        cmd.onState(PluginFormat.STATE_READY)
        cmd.commandSent()
        now += 5_000
        assertTrue(cmd.check())

        val e = PluginSessionState("VLC", { now })
        e.opened("a.avi")
        e.onError("unsupported codec")
        assertEquals("Плагін «VLC»: unsupported codec", e.state.error)
        assertFalse(e.pluginFault, "помилка файлу — не збій плагіна")
    }

    @Test
    fun base64RoundTrip() {
        for (n in 0..40) {
            val b = ByteArray(n) { (it * 37 + n).toByte() }
            assertTrue(b.contentEquals(B64.decode(B64.encode(b))))
            assertEquals(java.util.Base64.getEncoder().encodeToString(b), B64.encode(b))
        }
        assertTrue(byteArrayOf(1, 2, 3).contentEquals(B64.decode("AQID\n")))
    }

    @Test
    fun formatMatchesPublicContract() {
        val src = File("../media-plugin-api/src/main/java/io/github/lakie/treadmill/media/plugin/PluginContract.java").readText()
        mapOf("ARCHIVE_EXTENSION" to PluginFormat.ARCHIVE_EXTENSION, "MANIFEST" to PluginFormat.MANIFEST, "SIGNATURE" to PluginFormat.SIGNATURE, "PUBLIC_KEY" to PluginFormat.PUBLIC_KEY)
            .forEach { (k, v) -> assertTrue(src.contains("String $k = \"$v\";"), k) }
        mapOf(
            "CONTRACT_VERSION" to PluginFormat.CONTRACT_VERSION, "STATE_IDLE" to PluginFormat.STATE_IDLE, "STATE_PREPARING" to PluginFormat.STATE_PREPARING,
            "STATE_READY" to PluginFormat.STATE_READY, "STATE_PLAYING" to PluginFormat.STATE_PLAYING, "STATE_PAUSED" to PluginFormat.STATE_PAUSED,
            "STATE_COMPLETED" to PluginFormat.STATE_COMPLETED, "STATE_ERROR" to PluginFormat.STATE_ERROR,
        ).forEach { (k, v) -> assertTrue(src.contains("int $k = $v;"), k) }
    }

    // ---- сторожі ----

    private val app = File("../app/src/main")

    /** Сторонній код завантажується лише в ізольованому сервісі: DexClassLoader/System.load — тільки в PluginHostService. */
    @Test
    fun foreignCodeLoadsOnlyInIsolatedService() {
        val loaders = Regex("""DexClassLoader|PathClassLoader|BaseDexClassLoader|InMemoryDexClassLoader|DexFile|System\.load|System\.loadLibrary|Runtime\.getRuntime\(\)\.load|\.loadLibrary\(""")
        val hits = app.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, l -> if (loaders.containsMatchIn(l.substringBefore("//")) && !l.trimStart().startsWith("*")) "${f.relativeTo(app)}:${i + 1}" else null }
        }.toList()
        assertTrue(hits.isNotEmpty(), "сторож має що перевіряти")
        assertTrue(hits.all { it.startsWith("kotlin/io/github/lakie/treadmill/app/plugin/PluginHostService.kt:") }, hits.joinToString())
    }

    /** Сервіс плагінів оголошено ізольованим, в окремому процесі, не експортованим; інших сервісів з його класом немає. */
    @Test
    fun pluginServiceIsIsolated() {
        val manifest = File(app, "AndroidManifest.xml").readText()
        val m = Regex("""<service\b[^>]*android:name="\.app\.plugin\.PluginHostService"[^>]*>""", RegexOption.DOT_MATCHES_ALL).findAll(manifest).toList()
        assertEquals(1, m.size, "рівно одне оголошення")
        val decl = m[0].value
        assertTrue(decl.contains("""android:isolatedProcess="true""""), decl)
        assertTrue(decl.contains("""android:process=":plugin""""), decl)
        assertTrue(decl.contains("""android:exported="false""""), decl)
        // Інші компоненти в процесі :plugin не живуть.
        assertEquals(1, Regex("""android:process=":plugin"""").findAll(manifest).count())
    }

    /** Плагінна частина не має команд доріжки. */
    @Test
    fun pluginCodeHasNoTreadmillCommands() {
        val roots = listOf(
            File("src/main/kotlin"),
            File("../media-plugin-api/src/main"),
            File("../media-plugin-sample/src/main"),
            File(app, "kotlin/io/github/lakie/treadmill/app/plugin"),
        )
        roots.forEach { assertTrue(it.isDirectory, "немає ${it.path}") }
        val forbidden = Regex(
            """ITreadmill|TreadmillApi|ConsoleRuntime|ConsoleController|TreadmillPort|HumanTap|treadmill\.(link|control|api|protocol|serial)\b|""" +
                """\b`?stop`?\s*\(|::\s*`?stop\b|\b(setSpeed|setIncline|speedStep|inclineStep|speedPreset|inclinePreset|inclineZero|emulatorKey|resumeProgram|startProgram)\s*\(""",
        )
        val bad = roots.flatMap { r ->
            r.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java", "aidl") }.flatMap { f ->
                f.readLines().mapIndexedNotNull { i, l -> if (!l.trimStart().startsWith("*") && forbidden.containsMatchIn(l.substringBefore("//"))) "${f.name}:${i + 1}: ${l.trim()}" else null }
            }
        }
        assertEquals(emptyList(), bad)
    }
}
