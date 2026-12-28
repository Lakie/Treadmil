package io.github.lakie.treadmill.updater

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.TimeZone
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * QA (Ламайло): автооновлення без підтвердження. Повний перебір умов проти оракула «усі разом»,
 * вікно на всіх парах меж (через північ, порожнє), переходи на літній/зимовий час у Europe/Kyiv так,
 * як час рахує агент (Calendar), застарілі кадри через гейт, і рушій: випадкові рішення перед
 * завантаженням і перед встановленням, нездорова версія.
 */
class QaAutoUpdateTest {
    private val idle = ConsoleActivity(sessionActive = false, programActive = false, idleMillis = AutoUpdatePolicy.MIN_IDLE_MILLIS)

    @Test
    fun `full grid - allowed exactly when every condition holds, otherwise a non-empty reason`() {
        val windows = listOf(InstallWindow.DEFAULT, InstallWindow(23 * 60, 4 * 60), InstallWindow(60, 60))
        val consoles = listOf(
            null, idle, idle.copy(sessionActive = true), idle.copy(programActive = true), idle.copy(blocker = "іде маршрут"),
            idle.copy(idleMillis = AutoUpdatePolicy.MIN_IDLE_MILLIS - 1), idle.copy(idleMillis = -5), idle.copy(idleMillis = Long.MAX_VALUE),
        )
        var allowed = 0
        for (owner in listOf(false, true)) for (enabled in listOf(false, true)) for (w in windows) for (minute in listOf(0, 59, 60, 119, 120, 299, 300, 1379, 1380, 1439)) for (gate in TreadmillGate.entries) for (c in consoles) {
            val d = AutoUpdatePolicy.decide(AutoConditions(owner, enabled, w, minute, gate, c))
            val want = owner && enabled && minute in w && gate == TreadmillGate.SAFE_IDLE && c != null && !c.sessionActive && !c.programActive && c.blocker == null &&
                c.idleMillis >= AutoUpdatePolicy.MIN_IDLE_MILLIS
            if (want) {
                assertEquals(AutoDecision.Allowed, d)
                allowed++
            } else {
                assertTrue(assertIs<AutoDecision.Postponed>(d, "$owner $enabled $w $minute $gate $c").reason.isNotBlank())
            }
        }
        assertTrue(allowed > 0)
        // Невідомий стан (немає кадрів, консоль мовчить) — завжди «не ставити», хоч би що решта.
        assertEquals(
            "немає кадрів доріжки — спокій полотна не підтверджено",
            (AutoUpdatePolicy.decide(AutoConditions(true, true, InstallWindow.DEFAULT, 150, TreadmillGate.NO_FRAMES, idle)) as AutoDecision.Postponed).reason,
        )
    }

    @Test
    fun `window on every pair of borders on a 15 min grid - membership and length match stepping from the start`() {
        for (s in 0 until InstallWindow.DAY step 15) for (e in 0 until InstallWindow.DAY step 15) {
            val w = InstallWindow(s, e)
            val inside = BooleanArray(InstallWindow.DAY)
            if (s != e) {
                var m = s
                while (m != e) {
                    inside[m] = true
                    m = (m + 1) % InstallWindow.DAY
                }
            }
            for (m in 0 until InstallWindow.DAY) if ((m in w) != inside[m]) throw AssertionError("вікно ${w.label()}, хвилина $m")
            assertEquals(((e - s) % InstallWindow.DAY + InstallWindow.DAY) % InstallWindow.DAY, inside.count { it })
        }
        // Поза добою — не вікно; розбір «ГГ:ХХ» лише в межах.
        for (bad in listOf(-1 to 0, 0 to 1440, 1440 to 0)) {
            assertTrue(runCatching { InstallWindow(bad.first, bad.second) }.isFailure)
        }
        assertEquals(0, InstallWindow.parse("00:00"))
        assertEquals(1439, InstallWindow.parse(" 23:59 "))
        for (t in listOf("24:00", "12:60", "1200", "12:3:4", "", "ab:cd", "12:")) assertEquals(null, InstallWindow.parse(t), t)
        assertEquals("23:00–04:00", InstallWindow(23 * 60, 4 * 60).label())
    }

    /** Хвилина доби так, як її рахує агент (`AutoUpdate.decide`: Calendar місцевого часу). */
    private fun localMinutes(tz: TimeZone, fromUtc: Long, minutes: Int): List<Int> = (0 until minutes).map {
        val c = Calendar.getInstance(tz)
        c.timeInMillis = fromUtc + it * 60_000L
        c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    @Test
    fun `DST in Kyiv - the default window lasts 2 h on the spring night and 4 h on the autumn night, never outside it`() {
        val kyiv = TimeZone.getTimeZone("Europe/Kyiv")
        // 29.03.2026: 03:00 → 04:00 (UTC+2 → UTC+3). Вікно 02:00–05:00 = 00:00–02:00 UTC.
        val spring = localMinutes(kyiv, 1_774_735_200_000L /* 2026-03-28T22:00Z */, 8 * 60)
        assertEquals(120, spring.count { it in InstallWindow.DEFAULT }, "весна: 02:00–03:00 і 04:00–05:00")
        assertTrue((180 until 240).none { it in spring }, "03:xx цієї ночі не існує")
        // 25.10.2026: 04:00 → 03:00 (UTC+3 → UTC+2). 03:00–04:00 буває двічі.
        val autumn = localMinutes(kyiv, 1_792_879_200_000L /* 2026-10-24T22:00Z */, 8 * 60)
        assertEquals(240, autumn.count { it in InstallWindow.DEFAULT }, "осінь: година повторюється — вікно 4 год")
        // Вікно, що цілком лежить у «зниклій» годині, весняної ночі не настає зовсім (перевірка кожні 30 хв).
        assertEquals(0, spring.count { it in InstallWindow(3 * 60, 4 * 60) })
        // Через північ узимку/влітку однаково: 23:00–01:00 — дві години щоночі.
        assertEquals(120, localMinutes(kyiv, 1_792_879_200_000L - 3 * 3_600_000L, 6 * 60).count { it in InstallWindow(23 * 60, 60) })
    }

    @Test
    fun `stale frames - the service still has the port open but the link no longer says safe, that is BUSY and postponed`() {
        val stale = ServiceGateView(treadmillPort = true, portOpen = true, portError = false, openForMs = 600_000, bytesSinceOpen = 123_456, safeForUpdate = false)
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(stale) { error("порт тримає сервіс — агент його не відкриває") })
        // Кадри колись були, тепер тиша довше за зонд — не NO_FRAMES (доріжку під'єднано, стан невідомий).
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(stale.copy(openForMs = Long.MAX_VALUE)) { error("") })
        // Порт відкрито щойно й байтів ще немає — теж BUSY (ще не NO_FRAMES).
        assertEquals(TreadmillGate.BUSY, GateResolver.resolve(stale.copy(bytesSinceOpen = 0, openForMs = GateResolver.PROBE_MS - 1)) { error("") })
        for (gate in TreadmillGate.entries) {
            val d = AutoUpdatePolicy.decide(AutoConditions(true, true, InstallWindow.DEFAULT, 150, gate, idle))
            assertEquals(gate == TreadmillGate.SAFE_IDLE, d == AutoDecision.Allowed, "$gate")
        }
        // Зонд агента: будь-яка невизначеність — BUSY; NO_FRAMES лише «відкрився, читався, 0 байтів».
        for (opened in listOf(false, true)) for (err in listOf(false, true)) for (bytes in listOf(0L, 1L, 900L)) for (safe in listOf(false, true)) {
            val g = GateClassifier.classify(PortProbe(opened, err, bytes, safe))
            val want = when {
                !opened || err -> TreadmillGate.BUSY
                bytes == 0L -> TreadmillGate.NO_FRAMES
                safe -> TreadmillGate.SAFE_IDLE
                else -> TreadmillGate.BUSY
            }
            assertEquals(want, g, "$opened $err $bytes $safe")
        }
    }

    // ------------------------------------------------------------------ Рушій

    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val verifier = ManifestVerifier.fromBase64(java.util.Base64.getEncoder().encodeToString(keys.public.encoded))
    private val appPkg = "io.github.lakie.treadmill"
    private val updPkg = "io.github.lakie.treadmill.updater"
    private val apk = "qa apk".toByteArray()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun manifest(code: Int) =
        """{"schema":1,"channel":"dev","tag":"dev-main","repo":"Lakie/Treadmil","versionCode":$code,"versionName":"v$code","gitSha":"s","builtAt":"t",
            |"minUpdaterVersion":0,"minDbVersion":0,"assets":[{"role":"app","name":"treadmill-app.apk","packageName":"$appPkg","size":${apk.size},"sha256":"${sha(apk)}"}],"notes":""}""".trimMargin()

    private inner class Rig {
        val dir: File = Files.createTempDirectory("qa-ota").toFile()
        val files = HashMap<String, ByteArray>()
        val versions = hashMapOf(appPkg to 1041, updPkg to 1041)
        val installs = ArrayList<String>()
        var interactive = 0
        val store = InMemoryUpdateStore(OtaChannel.Dev("main"))
        var gates = ArrayDeque<TreadmillGate>()
        var now = 1_000_000L

        fun publish(code: Int) {
            val base = "https://github.com/Lakie/Treadmil/releases/download/dev-main/"
            val json = manifest(code).toByteArray()
            files[base + "manifest.json"] = json
            files[base + "manifest.json.sig"] = Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private)
                update(json)
                sign()
            }
            files[base + "treadmill-app.apk"] = apk
        }

        val engine = UpdateEngine(
            EngineConfig("Lakie/Treadmil", verifier, appPkg, updPkg, 1041, workDir = File(dir, "ota")),
            object : OtaHttp {
                override fun get(url: String, maxBytes: Int) = files[url] ?: throw IOException("404")
                override fun download(url: String, target: File, maxBytes: Long) = target.writeBytes(files[url] ?: throw IOException("404"))
            },
            object : Packages {
                val prev = File(dir, "prev.apk").apply { writeText("old") }
                override fun versionCode(packageName: String) = versions[packageName]
                override fun apkPath(packageName: String) = if (packageName == appPkg) prev.path else null
            },
            object : Installer {
                override fun silentAvailable() = true
                override fun canDowngrade() = false
                override fun install(apk: File, allowDowngrade: Boolean): InstallResult {
                    installs += apk.name
                    versions[appPkg] = 1042
                    return InstallResult(true, "Success")
                }

                override fun installInteractively(apk: File): Boolean {
                    interactive++
                    return true
                }
            },
            store, { gates.removeFirstOrNull() ?: TreadmillGate.SAFE_IDLE }, { now }, { Long.MAX_VALUE }, log = {},
        )
    }

    /**
     * Випадкові гейти й рішення консолі між викликами: встановлення — лише коли обидва рішення
     * (перед завантаженням і перед встановленням) «дозволено», друге бачить свіжий гейт, системного
     * вікна не буває ніколи.
     */
    @Test
    fun `random decisions around the download - installs only when both checks allow, the second sees the fresh gate`() {
        val rnd = Random(1042)
        repeat(120) {
            val rig = Rig()
            rig.publish(1042)
            val gs = List(3) { TreadmillGate.entries.random(rnd) }
            rig.gates = ArrayDeque(gs)
            val answers = List(2) { if (rnd.nextInt(3) == 0) AutoDecision.Postponed("x") else null }
            val seen = ArrayList<TreadmillGate>()
            val out = rig.engine.checkAuto { g ->
                seen += g
                answers.getOrNull(seen.size - 1) ?: AutoUpdatePolicy.decide(AutoConditions(true, true, InstallWindow.DEFAULT, 150, g, idle))
            }
            val first = gs[0]
            val firstOk = UpdatePolicy.decide(UpdateManifest.parse(manifest(1042).toByteArray()), "app", appPkg, InstalledState(1041, 1041, 0), OtaChannel.Dev("main"), first, true) is UpdateDecision.Install
            val expectInstall = firstOk && answers[0] == null && first == TreadmillGate.SAFE_IDLE && gs[1] == TreadmillGate.SAFE_IDLE && answers[1] == null
            assertEquals(if (expectInstall) CheckOutcome.INSTALLED else CheckOutcome.DEFERRED, out, "гейти $gs, відповіді $answers, бачив $seen")
            assertEquals(if (expectInstall) 1 else 0, rig.installs.size)
            assertEquals(0, rig.interactive)
            if (seen.size == 2) assertEquals(gs[1], seen[1], "друга перевірка — зі свіжим гейтом")
        }
    }

    @Test
    fun `an unhealthy version is marked bad and the auto path never installs it again, a newer build still goes`() {
        val rig = Rig()
        rig.publish(1042)
        assertEquals(CheckOutcome.INSTALLED, rig.engine.checkAuto { AutoDecision.Allowed })
        rig.now += HealthCheck.DEFAULT_TIMEOUT_MILLIS
        assertIs<HealthVerdict.RollBack>(rig.engine.evaluateHealth())
        assertEquals(setOf(1042), rig.store.badVersions)
        assertEquals(1, rig.installs.size, "Android не знижує версію — відкату немає")
        rig.versions[appPkg] = 1041 // людина відкотила через adb
        repeat(3) { assertEquals(CheckOutcome.REJECTED, rig.engine.checkAuto { AutoDecision.Allowed }) }
        assertEquals(1, rig.installs.size)
        rig.publish(1043)
        assertEquals(CheckOutcome.INSTALLED, rig.engine.checkAuto { AutoDecision.Allowed })
    }
}
