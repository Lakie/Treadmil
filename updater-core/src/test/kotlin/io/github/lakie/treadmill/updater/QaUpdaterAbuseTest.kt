package io.github.lakie.treadmill.updater

import org.junit.jupiter.api.Disabled
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 1: `:updater-core` під атакою і на межах — підроблений/пошкоджений маніфест,
 * чужий підпис, sha256, replay, інший канал/гілка/репозиторій, порожній ключ, відкат за 3 хв.
 * Тести з `@Disabled("BUG-…")` падають на коді 758320b — див. звіт QA.
 */
class QaUpdaterAbuseTest {
    private val keys = ecKeys()
    private val attacker = ecKeys()
    private val verifier = requireNotNull(ManifestVerifier.fromBase64(b64(keys.public.encoded)))
    private val dir: File = Files.createTempDirectory("ota-qa").toFile()
    private val apk = "new apk".toByteArray()
    private val updaterApk = "new updater".toByteArray()
    private val appPkg = "io.github.lakie.treadmill"
    private val updPkg = "io.github.lakie.treadmill.updater"
    private val base = "https://github.com/Lakie/Treadmil/releases/download/dev-main/"

    private fun ecKeys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun b64(b: ByteArray) = java.util.Base64.getEncoder().encodeToString(b)

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun manifest(
        code: Int,
        channel: String = "dev",
        tag: String = "dev-main",
        repo: String = "Lakie/Treadmil",
        appSha: String = sha(apk),
        appSize: Int = apk.size,
        withUpdater: Boolean = false,
        appName: String = "treadmill-app.apk",
    ): String {
        val assets = buildList {
            add("""{"role":"app","name":"$appName","packageName":"$appPkg","size":$appSize,"sha256":"$appSha"}""")
            if (withUpdater) add("""{"role":"updater","name":"treadmill-updater.apk","packageName":"$updPkg","size":${updaterApk.size},"sha256":"${sha(updaterApk)}"}""")
        }
        return """{"schema":1,"channel":"$channel","tag":"$tag","repo":"$repo","versionCode":$code,"versionName":"v$code",
            |"gitSha":"s","builtAt":"t","minUpdaterVersion":0,"minDbVersion":0,"assets":[${assets.joinToString(",")}],"notes":""}""".trimMargin()
    }

    private fun sign(b: ByteArray, key: java.security.PrivateKey = keys.private) = Signature.getInstance("SHA256withECDSA").run {
        initSign(key)
        update(b)
        sign()
    }

    private inner class Http : OtaHttp {
        val files = HashMap<String, ByteArray>()
        val requested = ArrayList<String>()
        fun publish(json: String, sig: ByteArray = sign(json.toByteArray()), app: ByteArray = apk, name: String = "treadmill-app.apk") {
            files[base + "manifest.json"] = json.toByteArray()
            files[base + "manifest.json.sig"] = sig
            files[base + name] = app
            files[base + "treadmill-updater.apk"] = updaterApk
        }
        override fun get(url: String, maxBytes: Int): ByteArray {
            requested += url
            val b = files[url] ?: throw IOException("404 $url")
            if (b.size > maxBytes) throw IOException("більше за $maxBytes")
            return b
        }
        override fun download(url: String, target: File, maxBytes: Long) {
            requested += url
            target.writeBytes(files[url] ?: throw IOException("404 $url"))
        }
    }

    private inner class Pkgs : Packages {
        val versions = hashMapOf(appPkg to 1041, updPkg to 1041)
        val previous = File(dir, "base.apk").apply { writeText("old apk") }
        override fun versionCode(packageName: String) = versions[packageName]
        override fun apkPath(packageName: String) = if (packageName == appPkg) previous.path else null
    }

    private inner class Inst(val pkgs: Pkgs) : Installer {
        val installs = ArrayList<Pair<String, Boolean>>()
        override fun install(apk: File, allowDowngrade: Boolean): InstallResult {
            val text = apk.readText()
            installs += text to allowDowngrade
            when (text) {
                "new apk" -> pkgs.versions[appPkg] = current
                "new updater" -> pkgs.versions[updPkg] = current
                "old apk" -> pkgs.versions[appPkg] = 1041
            }
            return InstallResult(true, "Success")
        }
        override fun installInteractively(apk: File) = false
        var current = 1042
    }

    private val http = Http()
    private val pkgs = Pkgs()
    private val installer = Inst(pkgs)
    private val store = InMemoryUpdateStore(OtaChannel.Dev("main"))
    private var gateCalls = 0
    private var gateFn: (Int) -> TreadmillGate = { TreadmillGate.SAFE_IDLE }
    private var now = 1_000_000L
    private val logs = ArrayList<String>()

    private fun engine(v: ManifestVerifier? = verifier) = UpdateEngine(
        EngineConfig("Lakie/Treadmil", v, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
        http, pkgs, installer, store, { gateFn(++gateCalls) }, { now }, { Long.MAX_VALUE }, log = { logs += it },
    )

    private fun noApkFetched() = http.requested.none { it.endsWith(".apk") }

    // ------------------------------------------------------------------ Підпис і маніфест

    @Test
    fun `manifest signed by a foreign key, empty, truncated or garbage signature is rejected, nothing downloaded`() {
        val json = manifest(1042)
        val good = sign(json.toByteArray())
        val bad = listOf(
            sign(json.toByteArray(), attacker.private),
            ByteArray(0),
            good.copyOf(good.size - 1),
            good + byteArrayOf(0),
            byteArrayOf(0x30, 0x00),
            sign(manifest(1043).toByteArray()), // валідний підпис іншого маніфесту
        )
        for (sig in bad) {
            http.requested.clear()
            http.publish(json, sig)
            assertEquals(CheckOutcome.REJECTED, engine().check(), "підпис ${sig.size} байтів прийнято")
            assertTrue(noApkFetched())
        }
        assertTrue(installer.installs.isEmpty())
    }

    @Test
    fun `random garbage signatures never throw out of verify`() {
        val bytes = manifest(1042).toByteArray()
        val r = Random(5)
        repeat(3_000) {
            val sig = ByteArray(r.nextInt(0, 120)) { r.nextInt(256).toByte() }
            if (r.nextBoolean() && sig.size > 2) { sig[0] = 0x30; sig[1] = (sig.size - 2).toByte() }
            assertFalse(verifier.verify(bytes, sig))
        }
    }

    @Test
    fun `signed but altered manifest bytes - whitespace, version bump, other sha - are rejected`() {
        val json = manifest(1042)
        val sig = sign(json.toByteArray())
        for (tampered in listOf(json + " ", json.replace("1042", "1043"), json.replace(sha(apk), sha("evil".toByteArray())))) {
            http.publish(tampered, sig)
            assertEquals(CheckOutcome.REJECTED, engine().check())
        }
        assertTrue(noApkFetched())
    }

    @Test
    fun `oversized manifest is refused before parsing`() {
        val big = manifest(1042).replace("\"notes\":\"\"", "\"notes\":\"" + "x".repeat(UpdateManifest.MAX_BYTES) + "\"")
        http.publish(big)
        assertEquals(CheckOutcome.ERROR, engine().check(), "HTTP-ліміт розміру маніфесту")
        assertTrue(installer.installs.isEmpty())
    }

    // ------------------------------------------------------------------ sha256

    @Test
    fun `apk whose sha256 or size differs from the signed manifest is deleted and never installed`() {
        http.publish(manifest(1042), app = "evil apk".toByteArray())
        assertEquals(CheckOutcome.REJECTED, engine().check())
        http.publish(manifest(1042, appSize = apk.size + 1))
        assertEquals(CheckOutcome.REJECTED, engine().check())
        assertTrue(installer.installs.isEmpty())
        assertFalse(File(dir, "ota/treadmill-app.apk").exists(), "не лишається файл для встановлення")
        assertFalse(File(dir, "ota/treadmill-app.apk.part").exists())
        assertNull(store.pending)
    }

    // ------------------------------------------------------------------ Версії, replay, канали

    @Test
    fun `replay of an older or the same signed manifest does nothing, not even a download`() {
        for (code in listOf(1041, 1040, 1)) {
            http.requested.clear()
            http.publish(manifest(code))
            assertEquals(CheckOutcome.UP_TO_DATE, engine().check(), "versionCode $code")
            assertTrue(noApkFetched())
        }
        assertTrue(installer.installs.isEmpty())
    }

    @Test
    fun `validly signed manifest of another channel, branch or repository is rejected`() {
        for (json in listOf(
            manifest(1042, channel = "stable", tag = "v1.0.0"),
            manifest(1042, tag = "dev-other"),
            manifest(1042, repo = "Evil/Treadmil"),
            manifest(1042, tag = "dev-main/../x"),
        )) {
            http.publish(json)
            assertEquals(CheckOutcome.REJECTED, engine().check(), json.take(80))
        }
        assertTrue(noApkFetched())
    }

    @Test
    fun `stable channel accepts only vX_Y_Z tags and never a dev manifest`() {
        val stable = OtaChannel.Stable
        val m = UpdateManifest.parse(manifest(1042, channel = "stable", tag = "v1.2.3").toByteArray())
        assertNull(stable.accepts("Lakie/Treadmil", m))
        assertTrue(stable.accepts("Lakie/Treadmil", m.copy(tag = "dev-main")) != null)
        assertTrue(stable.accepts("Lakie/Treadmil", m.copy(channel = "dev")) != null)
        assertTrue(OtaChannel.Dev("main").accepts("Lakie/Treadmil", m) != null)
    }

    @Test
    fun `a version marked bad after rollback is never installed again, a newer one is`() {
        store.badVersions = setOf(1042)
        http.publish(manifest(1042))
        assertEquals(CheckOutcome.REJECTED, engine().check())
        installer.current = 1043
        http.publish(manifest(1043))
        assertEquals(CheckOutcome.INSTALLED, engine().check())
    }

    // ------------------------------------------------------------------ Порожній ключ

    @Test
    fun `empty or blank public key disables OTA - no network at all`() {
        assertNull(ManifestVerifier.fromBase64(""))
        assertNull(ManifestVerifier.fromBase64("  \n\t "))
        http.publish(manifest(1042))
        assertEquals(CheckOutcome.DISABLED, engine(null).check())
        assertTrue(http.requested.isEmpty())
    }

    /**
     * BUG-7 (minor): `Agent.verifier()` ловить лише IllegalArgumentException, а ключ, що є валідним
     * base64, але не SubjectPublicKeyInfo EC (наприклад, «AAAA» чи RSA), кидає InvalidKeySpecException —
     * агент падає на кожній перевірці замість «OTA вимкнено». Кроки: зібрати :updater з
     * `-PotaManifestPubkey=AAAA`, відкрити сторінку агента → «Перевірити зараз» → краш UpdateService.
     */
    @Disabled("BUG-7: некоректний ключ маніфесту кидає не IllegalArgumentException")
    @Test
    fun `BUG-7 a malformed public key fails as IllegalArgumentException, which Agent treats as OTA disabled`() {
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair().public.encoded
        for (key in listOf("AAAA", b64(rsa), b64(ByteArray(91)))) {
            val e = runCatching { ManifestVerifier.fromBase64(key) }.exceptionOrNull()
            assertTrue(e is IllegalArgumentException, "ключ '${key.take(10)}…': ${e?.javaClass?.name}")
        }
    }

    // ------------------------------------------------------------------ Гейт

    @Test
    fun `gate is asked before download and again right before install, BUSY or NO_FRAMES on stable defers`() {
        gateFn = { n -> if (n == 1) TreadmillGate.SAFE_IDLE else TreadmillGate.BUSY }
        http.publish(manifest(1042))
        assertEquals(CheckOutcome.DEFERRED, engine().check())
        assertTrue(installer.installs.isEmpty())
        assertNull(store.pending)

        store.channel = OtaChannel.Stable
        val m = UpdateManifest.parse(manifest(1042, channel = "stable", tag = "v1.0.0").toByteArray())
        val installed = InstalledState(1041, 1041, 0)
        assertTrue(UpdatePolicy.decide(m, "app", appPkg, installed, OtaChannel.Stable, TreadmillGate.NO_FRAMES, false) is UpdateDecision.Deferred)
        assertTrue(UpdatePolicy.decide(m, "app", appPkg, installed, OtaChannel.Stable, TreadmillGate.SAFE_IDLE, false) is UpdateDecision.Deferred)
        assertTrue(UpdatePolicy.decide(m, "app", appPkg, installed, OtaChannel.Stable, TreadmillGate.BUSY, true) is UpdateDecision.Deferred, "підтвердження не обходить BUSY")
    }

    // ------------------------------------------------------------------ Відкат за 3 хв

    @Test
    fun `rollback boundary - waiting at 2_59, rollback at 3_00, crash loop rolls back early`() {
        http.publish(manifest(1042))
        val e = engine()
        assertEquals(CheckOutcome.INSTALLED, e.check())
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS - 1_000
        assertEquals(HealthVerdict.Waiting, e.evaluateHealth())
        now += 1_000
        assertTrue(e.evaluateHealth() is HealthVerdict.RollBack)
        assertEquals("old apk" to true, installer.installs.last())

        // Цикл падінь: три старти без «здоровий» — відкат, не чекаючи 3 хв.
        installer.current = 1043
        http.publish(manifest(1043))
        assertEquals(CheckOutcome.INSTALLED, e.check())
        repeat(3) { e.onAppStartedWithoutHealth() }
        assertTrue(e.evaluateHealth() is HealthVerdict.RollBack)
        assertEquals(setOf(1042, 1043), store.badVersions)
    }

    @Test
    fun `health from an old version or a spoofed version code does not confirm the new one`() {
        http.publish(manifest(1042))
        val e = engine()
        e.check()
        e.onHealthy(1041)
        e.onHealthy(-1)
        assertTrue(store.pending != null)
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS
        assertTrue(e.evaluateHealth() is HealthVerdict.RollBack)
    }

    /**
     * BUG-8 (major): відкат ставить APK без гейту. Р7.4 і умова вето: «OTA встановлює лише в IDLE,
     * з повторною перевіркою перед встановленням». `evaluateHealth()` викликає `pm install -r -d`
     * будь-коли, зокрема поки людина біжить (полотно веде клавіатура, а :app зависла чи падає).
     * Встановлення вбиває процес :app посеред тренування, без prepareForUpdate.
     */
    @Disabled("BUG-8: відкат ігнорує гейт доріжки")
    @Test
    fun `BUG-8 automatic rollback waits while the treadmill is busy`() {
        http.publish(manifest(1042))
        val e = engine()
        assertEquals(CheckOutcome.INSTALLED, e.check())
        gateFn = { TreadmillGate.BUSY }
        now += HealthCheck.DEFAULT_TIMEOUT_MILLIS
        e.evaluateHealth()
        assertEquals(1, installer.installs.size, "поки BUSY — жодного pm install")
        assertTrue(store.pending != null, "відкат відкладено, а не забуто")
    }

    /**
     * BUG-9 (major): якщо в одному проході :app встановлено, а :updater відкладено (гейт змінився між
     * ролями) або відхилено, `check()` повертає DEFERRED/REJECTED замість INSTALLED. UpdateService
     * планує перевірку здоров'я лише при INSTALLED → відкат «за 3 хв» не запланований; він станеться
     * лише на наступній періодичній перевірці (dev — 5 хв, stable — до 4 год). Те саме, коли :updater
     * встановлюється в тому ж проході: pm вбиває процес агента до `scheduleHealthCheck`.
     */
    @Disabled("BUG-9: встановлення :app губиться в результаті check(), якщо роль updater не UP_TO_DATE")
    @Test
    fun `BUG-9 check reports INSTALLED when the app was installed even if the updater role was deferred`() {
        gateFn = { n -> if (n <= 2) TreadmillGate.SAFE_IDLE else TreadmillGate.BUSY }
        http.publish(manifest(1042, withUpdater = true))
        val outcome = engine().check()
        assertEquals(1042, pkgs.versions[appPkg], "передумова: :app встановлено")
        assertTrue(store.pending != null)
        assertEquals(CheckOutcome.INSTALLED, outcome, "інакше UpdateService не запланує перевірку здоров'я")
    }
}
