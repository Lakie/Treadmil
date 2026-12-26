package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatePolicyTest {
    private val pkg = "io.github.lakie.treadmill"
    private fun manifest(versionCode: Int = 1042, channel: String = "dev", tag: String = "dev-main", minUpdater: Int = 0) = UpdateManifest(
        1, channel, tag, "Lakie/Treadmil", versionCode, "v", "sha", "t", minUpdater, 0,
        listOf(ManifestAsset("app", "treadmill-app.apk", pkg, 1_000, "a".repeat(64))), "",
    )
    private val installed = InstalledState(versionCode = 1041, updaterVersionCode = 1, dbVersion = 1)
    private val dev = OtaChannel.Dev("main")

    private fun decide(
        m: UpdateManifest = manifest(),
        i: InstalledState = installed,
        channel: OtaChannel = dev,
        gate: TreadmillGate = TreadmillGate.SAFE_IDLE,
        confirmed: Boolean = false,
    ) = UpdatePolicy.decide(m, "app", pkg, i, channel, gate, confirmed)

    @Test
    fun `newer dev build installs when idle, never while busy`() {
        assertEquals(UpdateDecision.Install(manifest().assets[0], 1042), decide())
        assertIs<UpdateDecision.Deferred>(decide(gate = TreadmillGate.BUSY))
        assertIs<UpdateDecision.Deferred>(decide(gate = TreadmillGate.BUSY, confirmed = true))
    }

    @Test
    fun `same or older version is up to date, rollback only explicitly`() {
        assertEquals(UpdateDecision.UpToDate, decide(m = manifest(1041)))
        assertEquals(UpdateDecision.UpToDate, decide(m = manifest(1000)))
        assertIs<UpdateDecision.Install>(decide(i = installed.copy(versionCode = null)))
    }

    @Test
    fun `no frames - dev installs automatically, stable needs confirmation`() {
        assertIs<UpdateDecision.Install>(decide(gate = TreadmillGate.NO_FRAMES))
        val stable = manifest(channel = "stable", tag = "v0.2.0")
        assertIs<UpdateDecision.Deferred>(decide(m = stable, channel = OtaChannel.Stable, gate = TreadmillGate.NO_FRAMES))
        assertIs<UpdateDecision.Install>(decide(m = stable, channel = OtaChannel.Stable, gate = TreadmillGate.NO_FRAMES, confirmed = true))
        assertIs<UpdateDecision.Deferred>(decide(m = stable, channel = OtaChannel.Stable))
    }

    @Test
    fun `bad versions, old updater, wrong package and low space are refused`() {
        assertIs<UpdateDecision.Rejected>(decide(i = installed.copy(badVersions = setOf(1042))))
        assertIs<UpdateDecision.Rejected>(decide(m = manifest(minUpdater = 5)))
        assertIs<UpdateDecision.Rejected>(UpdatePolicy.decide(manifest(), "app", "other.pkg", installed, dev, TreadmillGate.SAFE_IDLE, false))
        assertIs<UpdateDecision.Rejected>(UpdatePolicy.decide(manifest(), "updater", pkg, installed, dev, TreadmillGate.SAFE_IDLE, false))
        assertIs<UpdateDecision.Deferred>(decide(i = installed.copy(freeBytes = 2_000)))
    }

    @Test
    fun `channel URLs and acceptance`() {
        assertEquals("https://github.com/Lakie/Treadmil/releases/latest/download/manifest.json", OtaChannel.Stable.manifestUrl("Lakie/Treadmil"))
        assertEquals("https://github.com/Lakie/Treadmil/releases/download/dev-main/manifest.json.sig", dev.signatureUrl("Lakie/Treadmil"))
        val stable = manifest(channel = "stable", tag = "v0.2.0")
        assertEquals(
            "https://github.com/Lakie/Treadmil/releases/download/v0.2.0/treadmill-app.apk",
            OtaChannel.Stable.assetUrl("Lakie/Treadmil", stable, stable.assets[0]),
        )
        assertNull(dev.accepts("Lakie/Treadmil", manifest()))
        assertNull(OtaChannel.Stable.accepts("lakie/treadmil", stable))
        assertTrue(dev.accepts("Fork/Treadmil", manifest()) != null)
        assertTrue(OtaChannel.Dev("feature").accepts("Lakie/Treadmil", manifest()) != null)
        assertTrue(OtaChannel.Stable.accepts("Lakie/Treadmil", manifest()) != null)
        assertTrue(OtaChannel.Stable.accepts("Lakie/Treadmil", manifest(channel = "stable", tag = "dev-main")) != null)
    }

    @Test
    fun `branch slug matches release_yml`() {
        // Значення з локального прогону кроку plan (bash: tr/sed/sha256sum).
        assertEquals("main", OtaChannel.slug("main"))
        assertEquals("claude-affectionate-heisenberg-qs33lf-fdc636", OtaChannel.slug("claude/affectionate-heisenberg-qs33lf"))
        assertEquals("dev-claude-affectionate-heisenberg-qs33lf-fdc636", OtaChannel.Dev("claude/affectionate-heisenberg-qs33lf").tag)
    }

    @Test
    fun `health check - healthy, waiting, timeout, crash loop, not installed`() {
        val p = PendingInstall(pkg, 1042, 1041, "/data/data/x/prev.apk", installedAtMillis = 1_000)
        assertEquals(HealthVerdict.Healthy, HealthCheck.evaluate(p, 5_000, 1042, 1042))
        assertEquals(HealthVerdict.Waiting, HealthCheck.evaluate(p, 60_000, null, 1042))
        val timeout = HealthCheck.evaluate(p, 1_000 + HealthCheck.DEFAULT_TIMEOUT_MILLIS, null, 1042)
        assertEquals("/data/data/x/prev.apk", (timeout as HealthVerdict.RollBack).apkPath)
        assertIs<HealthVerdict.RollBack>(HealthCheck.evaluate(p.copy(startsWithoutHealth = 3), 2_000, null, 1042))
        assertEquals(HealthVerdict.Waiting, HealthCheck.evaluate(p, 500, null, 1042), "годинник назад — не відкат")
        assertIs<HealthVerdict.CannotRollBack>(HealthCheck.evaluate(p.copy(previousApkPath = null), 10_000_000, null, 1042))
        assertIs<HealthVerdict.NotInstalled>(HealthCheck.evaluate(p, 5_000, null, 1041))
        assertIs<HealthVerdict.Waiting>(HealthCheck.evaluate(p, 5_000, 1041, 1042))
    }

    @Test
    fun `install command uses pm via su and refuses unsafe paths`() {
        assertEquals(listOf("su", "0", "sh", "-c", "pm install -r /data/local/tmp/a.apk"), InstallCommands.install("/data/local/tmp/a.apk"))
        assertEquals("pm install -r -d /x/b.apk", InstallCommands.install("/x/b.apk", allowDowngrade = true).last())
        listOf("a.apk", "/x/a.apk; reboot", "/x/../a.apk", "/x/a b.apk", "/x/a.zip", "/x/\$(id).apk").forEach {
            kotlin.test.assertFailsWith<IllegalArgumentException>(it) { InstallCommands.install(it) }
        }
        assertTrue(InstallCommands.isSuccess("Success\n"))
        assertTrue(!InstallCommands.isSuccess("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"))
    }
}
