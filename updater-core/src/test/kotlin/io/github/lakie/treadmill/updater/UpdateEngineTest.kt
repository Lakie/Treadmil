package io.github.lakie.treadmill.updater

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateEngineTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val verifier = ManifestVerifier.fromBase64(java.util.Base64.getEncoder().encodeToString(keys.public.encoded))
    private val dir: File = Files.createTempDirectory("ota").toFile()
    private val apkBytes = "new apk".toByteArray()
    private val updaterBytes = "new updater".toByteArray()
    private val appPkg = "io.github.lakie.treadmill"
    private val updPkg = "io.github.lakie.treadmill.updater"

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun manifestJson(code: Int, apk: ByteArray = apkBytes, withUpdater: Boolean = false): String {
        val assets = buildList {
            add("""{"role":"app","name":"treadmill-app.apk","packageName":"$appPkg","size":${apk.size},"sha256":"${sha(apk)}"}""")
            if (withUpdater) {
                add("""{"role":"updater","name":"treadmill-updater.apk","packageName":"$updPkg","size":${updaterBytes.size},"sha256":"${sha(updaterBytes)}"}""")
            }
        }
        return """{"schema":1,"channel":"dev","tag":"dev-main","repo":"Lakie/Treadmil","versionCode":$code,"versionName":"v$code",
            |"gitSha":"s","builtAt":"t","minUpdaterVersion":0,"minDbVersion":0,"assets":[${assets.joinToString(",")}],"notes":""}""".trimMargin()
    }

    private fun sign(b: ByteArray) = Signature.getInstance("SHA256withECDSA").run {
        initSign(keys.private)
        update(b)
        sign()
    }

    private inner class FakeHttp : OtaHttp {
        val files = HashMap<String, ByteArray>()
        val requested = ArrayList<String>()

        fun publish(json: String, apk: ByteArray = apkBytes, signature: ByteArray? = null) {
            val base = "https://github.com/Lakie/Treadmil/releases/download/dev-main/"
            files[base + "manifest.json"] = json.toByteArray()
            files[base + "manifest.json.sig"] = signature ?: sign(json.toByteArray())
            files[base + "treadmill-app.apk"] = apk
            files[base + "treadmill-updater.apk"] = updaterBytes
        }

        override fun get(url: String, maxBytes: Int): ByteArray {
            requested += url
            return files[url] ?: throw IOException("404 $url")
        }

        override fun download(url: String, target: File, maxBytes: Long) {
            requested += url
            target.writeBytes(files[url] ?: throw IOException("404 $url"))
        }
    }

    private inner class FakePackages : Packages {
        val versions = HashMap<String, Int>()
        val previous = File(dir, "installed-base.apk").apply { writeText("old apk") }
        override fun versionCode(packageName: String) = versions[packageName]
        override fun apkPath(packageName: String) = if (packageName == appPkg) previous.path else null
    }

    private inner class FakeInstaller(val packages: FakePackages) : Installer {
        val installs = ArrayList<Pair<String, Boolean>>()
        var succeed = true
        var silent = true
        var interactive = 0

        override fun silentAvailable(): Boolean = silent
        var downgrade = true

        override fun canDowngrade(): Boolean = silent && downgrade
        var installAs: (File) -> Pair<String, Int>? = { null }

        override fun install(apk: File, allowDowngrade: Boolean): InstallResult {
            installs += apk.readText() to allowDowngrade
            if (!succeed) return InstallResult(false, "Failure [INSTALL_FAILED_X]")
            installAs(apk)?.let { (p, v) -> packages.versions[p] = v }
            return InstallResult(true, "Success")
        }

        override fun installInteractively(apk: File): Boolean {
            interactive++
            return true
        }
    }

    private val http = FakeHttp()
    private val packages = FakePackages().apply {
        versions[appPkg] = 1041
        versions[updPkg] = 1041
    }
    private val installer = FakeInstaller(packages)
    private val store = InMemoryUpdateStore(OtaChannel.Dev("main"))
    private var gate = TreadmillGate.SAFE_IDLE
    private var now = 1_000_000L
    val logs = ArrayList<String>()

    private fun engine(verifierOverride: ManifestVerifier? = verifier) = UpdateEngine(
        EngineConfig("Lakie/Treadmil", verifierOverride, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
        http, packages, installer, store, { gate }, { now }, { Long.MAX_VALUE }, log = { logs += it },
    )

    @Test
    fun `new signed build is downloaded, verified and installed, previous apk kept`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        assertEquals(CheckOutcome.INSTALLED, engine().check())
        assertEquals(listOf("new apk" to false), installer.installs)
        val pending = requireNotNull(store.pending)
        assertEquals(1042, pending.newVersionCode)
        assertEquals("old apk", File(requireNotNull(pending.previousApkPath)).readText())
        assertTrue(http.requested.all { it.startsWith("https://github.com/Lakie/Treadmil/releases/download/dev-main/") })
    }

    @Test
    fun `fresh install - the work dir does not exist yet, free space is still measured and the update goes`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        val work = File(dir, "fresh/files/ota")
        assertTrue(!work.exists())
        val e = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = work),
            http, packages, installer, store, gate = { gate }, clock = { now }, log = { logs += it },
        )
        assertEquals(CheckOutcome.INSTALLED, e.check(), logs.joinToString("\n"))
        assertTrue(logs.none { it.contains("мало місця") })
    }

    @Test
    fun `the gate (and the agent's port probe) is asked only when there is a candidate to install`() {
        var gateCalls = 0
        fun e() = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
            http, packages, installer, store, { gateCalls++; gate }, { now }, { Long.MAX_VALUE }, log = { logs += it },
        )
        http.publish(manifestJson(1041))
        assertEquals(CheckOutcome.UP_TO_DATE, e().check())
        assertEquals(0, gateCalls, "актуальна версія — порт не зондуємо")
        http.publish(manifestJson(1042))
        installer.silent = false
        assertEquals(CheckOutcome.AWAITING_USER, e().check())
        assertEquals(0, gateCalls, "спосіб c з розкладу лише готує файл")
        gate = TreadmillGate.BUSY
        assertEquals(CheckOutcome.DEFERRED, e().check(userConfirmed = true, allowInteractive = true))
        assertTrue(gateCalls >= 1, "перед встановленням гейт обов'язковий")
    }

    @Test
    fun `OTA disabled without a key, nothing is fetched`() {
        assertEquals(CheckOutcome.DISABLED, engine(verifierOverride = null).check())
        assertTrue(http.requested.isEmpty())
    }

    @Test
    fun `bad signature, wrong sha and busy treadmill never install`() {
        http.publish(manifestJson(1042), signature = sign("other".toByteArray()))
        assertEquals(CheckOutcome.REJECTED, engine().check())

        http.publish(manifestJson(1042), apk = "tampered".toByteArray())
        assertEquals(CheckOutcome.REJECTED, engine().check())

        http.publish(manifestJson(1042))
        gate = TreadmillGate.BUSY
        assertEquals(CheckOutcome.DEFERRED, engine().check())
        assertTrue(installer.installs.isEmpty())
        assertNull(store.pending)
    }

    @Test
    fun `gate re-checked right before install`() {
        http.publish(manifestJson(1042))
        var calls = 0
        val e = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
            http, packages, installer, store,
            { if (calls++ == 0) TreadmillGate.SAFE_IDLE else TreadmillGate.BUSY }, { now }, { Long.MAX_VALUE }, log = { logs += it },
        )
        assertEquals(CheckOutcome.DEFERRED, e.check())
        assertTrue(installer.installs.isEmpty())
    }

    @Test
    fun `app first, then the agent itself`() {
        http.publish(manifestJson(1042, withUpdater = true))
        installer.installAs = { if (it.readText() == "new apk") appPkg to 1042 else updPkg to 1042 }
        assertEquals(CheckOutcome.INSTALLED, engine().check())
        assertEquals(listOf("new apk", "new updater"), installer.installs.map { it.first })
    }

    @Test
    fun `pm failure shows the system dialog only on an explicit action, never from the schedule`() {
        http.publish(manifestJson(1042))
        installer.succeed = false
        assertEquals(CheckOutcome.INSTALL_FAILED, engine().check())
        assertEquals(0, installer.interactive)
        assertEquals(CheckOutcome.INTERACTIVE, engine().check(userConfirmed = true, allowInteractive = true))
        assertEquals(1, installer.interactive)
        assertNull(store.pending)
    }

    @Test
    fun `way c - the schedule only prepares the file, the dialog opens on the human button without closing the link`() {
        http.publish(manifestJson(1042))
        installer.silent = false
        var prepared = 0
        val e = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
            http, packages, installer, store, { gate }, { now }, { Long.MAX_VALUE },
            beforeInstall = { prepared++; true }, log = { logs += it },
        )
        assertEquals(CheckOutcome.AWAITING_USER, e.check())
        assertEquals(0, prepared, "з розкладу лінк не закриваємо")
        assertEquals(0, installer.interactive)
        assertNull(store.pending)
        gate = TreadmillGate.BUSY
        assertEquals(CheckOutcome.DEFERRED, e.check(userConfirmed = true, allowInteractive = true), "полотно рухається — діалогу немає")
        assertEquals(0, installer.interactive)
        gate = TreadmillGate.SAFE_IDLE
        val downloads = http.requested.count { it.endsWith(".apk") }
        assertEquals(CheckOutcome.INTERACTIVE, e.check(userConfirmed = true, allowInteractive = true))
        assertEquals(downloads, http.requested.count { it.endsWith(".apk") }, "перевірений файл не качаємо вдруге")
        assertEquals(0, prepared, "спосіб c: лінк не закриваємо — консоль бачить полотно, поки висить діалог")
        assertEquals(1, installer.interactive)
        assertTrue(installer.installs.isEmpty(), "тихого встановлення не пробуємо")
        assertEquals(1042, requireNotNull(store.pending).newVersionCode, "чекаємо здоров'я нової версії")
        e.onInteractiveResult(installed = false, detail = "скасовано")
        assertNull(store.pending, "діалог скасовано — нічого не чекаємо")
    }

    @Test
    fun `way c - a bad version cannot be rolled back automatically, it is only marked bad`() {
        http.publish(manifestJson(1042))
        installer.silent = false
        val e = engine()
        assertEquals(CheckOutcome.INTERACTIVE, e.check(userConfirmed = true, allowInteractive = true))
        packages.versions[appPkg] = 1042 // людина підтвердила діалог
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS + 60_000
        assertTrue(e.evaluateHealth() is HealthVerdict.RollBack)
        assertTrue(installer.installs.isEmpty())
        assertEquals(setOf(1042), store.badVersions)
        assertNull(store.pending)
        assertEquals(false, e.rollBackManually())
    }

    private fun engineWith(inspector: ApkInspector?, signers: Set<String>, onWatch: () -> Unit = {}) = UpdateEngine(
        EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota"), expectedSigners = signers),
        http, packages, installer, store, { gate }, { now }, { Long.MAX_VALUE }, log = { logs += it },
        inspector = inspector, onHealthWatchStarted = onWatch,
    )

    @Test
    fun `APK contents must match the manifest package, version and the agent certificate`() {
        http.publish(manifestJson(1042))
        val cert = setOf("aa")
        val bad = listOf(
            ApkInfo("evil.pkg", 1042, cert),
            ApkInfo(appPkg, 1043, cert),
            ApkInfo(appPkg, 1042, setOf("bb")),
        )
        for (info in bad) assertEquals(CheckOutcome.REJECTED, engineWith({ info }, cert).check(), "$info")
        assertEquals(CheckOutcome.REJECTED, engineWith({ null }, cert).check())
        assertEquals(CheckOutcome.REJECTED, engineWith({ ApkInfo(appPkg, 1042, cert) }, emptySet()).check(), "без сертифіката агента — не ставимо")
        assertTrue(installer.installs.isEmpty())
        installer.installAs = { appPkg to 1042 }
        assertEquals(CheckOutcome.INSTALLED, engineWith({ ApkInfo(appPkg, 1042, cert) }, cert).check())
    }

    @Test
    fun `service refusing prepareForUpdate defers the install and arms nothing`() {
        http.publish(manifestJson(1042))
        var prepared = 0
        var watched = 0
        val e = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
            http, packages, installer, store, { gate }, { now }, { Long.MAX_VALUE },
            beforeInstall = { prepared++; false }, log = { logs += it }, onHealthWatchStarted = { watched++ },
        )
        assertEquals(CheckOutcome.DEFERRED, e.check())
        assertEquals(1, prepared)
        assertEquals(0, watched)
        assertTrue(installer.installs.isEmpty())
        assertNull(store.pending)
    }

    @Test
    fun `health watch is scheduled before pm install`() {
        http.publish(manifestJson(1042))
        var watchedBeforeInstall = false
        installer.installAs = { appPkg to 1042 }
        engineWith(null, emptySet(), onWatch = { watchedBeforeInstall = installer.installs.isEmpty() }).check()
        assertTrue(watchedBeforeInstall)
    }

    @Test
    fun `clock going back restarts the health timer instead of rolling back`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        val e = engine()
        e.check()
        now -= 10_000_000 // годинник назад
        assertEquals(HealthVerdict.Waiting, e.evaluateHealth())
        assertEquals(now, store.pending?.installedAtMillis)
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS - 1
        assertEquals(HealthVerdict.Waiting, e.evaluateHealth())
    }

    @Test
    fun `an asset named like the previous copy cannot overwrite it`() {
        val evil = """{"schema":1,"channel":"dev","tag":"dev-main","repo":"Lakie/Treadmil","versionCode":1042,"versionName":"v",
            |"gitSha":"s","builtAt":"t","minUpdaterVersion":0,"minDbVersion":0,"assets":[{"role":"app","name":"app.apk",
            |"packageName":"$appPkg","size":${apkBytes.size},"sha256":"${sha(apkBytes)}"}],"notes":""}""".trimMargin()
        http.publish(evil)
        http.files["https://github.com/Lakie/Treadmil/releases/download/dev-main/app.apk"] = apkBytes
        installer.installAs = { appPkg to 1042 }
        engine().check()
        assertEquals("old apk", File(requireNotNull(store.pending?.previousApkPath)).readText())
    }

    @Test
    fun `no health signal in 3 minutes rolls back with -d and marks the version bad`() {
        http.publish(manifestJson(1042))
        installer.installAs = { if (it.readText() == "new apk") appPkg to 1042 else appPkg to 1041 }
        val e = engine()
        e.check()
        now += 60_000
        assertEquals(HealthVerdict.Waiting, e.evaluateHealth())
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS
        assertTrue(e.evaluateHealth() is HealthVerdict.RollBack)
        assertEquals("old apk" to true, installer.installs.last())
        assertEquals(setOf(1042), store.badVersions)
        assertEquals(1041, packages.versions[appPkg])
        // Погану версію більше не ставимо.
        assertEquals(CheckOutcome.REJECTED, e.check())
    }

    @Test
    fun `health signal confirms the new version`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        val e = engine()
        e.check()
        e.onHealthy(1042)
        assertNull(store.pending)
        now += 10 * HealthCheck.DEFAULT_TIMEOUT_MILLIS
        assertNull(e.evaluateHealth())
        assertEquals(1, installer.installs.size)
    }

    @Test
    fun `up to date does nothing`() {
        http.publish(manifestJson(1041))
        assertEquals(CheckOutcome.UP_TO_DATE, engine().check())
        assertTrue(installer.installs.isEmpty())
    }

    // ------------------------------------------------------------ Автооновлення (device owner)

    @Test
    fun `auto - allowed conditions install silently, decision asked before download and again right before install`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        val gates = ArrayList<TreadmillGate>()
        assertEquals(CheckOutcome.INSTALLED, engine().checkAuto { g -> gates += g; AutoDecision.Allowed })
        assertEquals(listOf("new apk" to false), installer.installs)
        assertEquals(2, gates.size, "перед завантаженням і безпосередньо перед встановленням")
        assertEquals(0, installer.interactive)
    }

    @Test
    fun `auto - postponed before download - nothing is downloaded or installed`() {
        http.publish(manifestJson(1042))
        assertEquals(CheckOutcome.DEFERRED, engine().checkAuto { AutoDecision.Postponed("поза вікном 02:00–05:00") })
        assertTrue(installer.installs.isEmpty())
        assertTrue(http.requested.none { it.endsWith(".apk") })
        assertTrue(logs.any { it.contains("автооновлення відкладено — поза вікном") })
    }

    @Test
    fun `auto - a condition broke during the download - not installed, postponed, next allowed pass installs from cache`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        var calls = 0
        val e = engine()
        assertEquals(CheckOutcome.DEFERRED, e.checkAuto { if (++calls == 1) AutoDecision.Allowed else AutoDecision.Postponed("полотно рухалось або стан доріжки невідомий") })
        assertTrue(installer.installs.isEmpty())
        assertNull(store.pending, "здоров'я не чекаємо — нічого не ставили")
        assertTrue(logs.any { it.contains("відкладено перед встановленням — полотно рухалось") })
        assertEquals(CheckOutcome.INSTALLED, e.checkAuto { AutoDecision.Allowed })
        assertTrue(logs.any { it.contains("уже завантажено") })
    }

    @Test
    fun `auto - the fresh gate goes into the second check - no frames right before install postpones`() {
        http.publish(manifestJson(1042))
        var n = 0
        val e = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
            http, packages, installer, store, { if (n++ == 0) TreadmillGate.SAFE_IDLE else TreadmillGate.NO_FRAMES }, { now }, { Long.MAX_VALUE }, log = { logs += it },
        )
        val seen = ArrayList<TreadmillGate>()
        assertEquals(CheckOutcome.DEFERRED, e.checkAuto { g -> seen += g; if (g == TreadmillGate.SAFE_IDLE) AutoDecision.Allowed else AutoDecision.Postponed("рух") })
        assertEquals(listOf(TreadmillGate.SAFE_IDLE, TreadmillGate.NO_FRAMES), seen)
        assertTrue(installer.installs.isEmpty())
    }

    @Test
    fun `auto - without silent install (not a device owner) nothing happens`() {
        http.publish(manifestJson(1042))
        installer.silent = false
        assertEquals(CheckOutcome.DEFERRED, engine().checkAuto { AutoDecision.Allowed })
        assertTrue(installer.installs.isEmpty())
        assertEquals(0, installer.interactive)
    }

    @Test
    fun `auto - an unhealthy version is not rolled back by downgrade and is never installed again`() {
        http.publish(manifestJson(1042))
        installer.installAs = { appPkg to 1042 }
        installer.downgrade = false
        val e = engine()
        assertEquals(CheckOutcome.INSTALLED, e.checkAuto { AutoDecision.Allowed })
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS + 60_000
        assertTrue(e.evaluateHealth() is HealthVerdict.RollBack)
        assertEquals(1, installer.installs.size, "Android не знижує версію — відкату-встановлення немає")
        assertEquals(setOf(1042), store.badVersions)
        assertNull(store.pending)
        // Та сама збірка наступної ночі: стоїть 1042 → UP_TO_DATE; якщо стоїть стара — відхилено.
        packages.versions[appPkg] = 1041
        assertEquals(CheckOutcome.REJECTED, e.checkAuto { AutoDecision.Allowed })
        assertEquals(1, installer.installs.size)
    }
}
