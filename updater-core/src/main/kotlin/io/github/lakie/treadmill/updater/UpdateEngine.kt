package io.github.lakie.treadmill.updater

import java.io.File
import java.io.IOException

/** HTTP для OTA: лише GET прямих URL, з обмеженням розміру. */
public interface OtaHttp {
    @Throws(IOException::class)
    public fun get(url: String, maxBytes: Int): ByteArray

    @Throws(IOException::class)
    public fun download(url: String, target: File, maxBytes: Long)
}

/** Встановлені пакети. */
public interface Packages {
    public fun versionCode(packageName: String): Int?

    /** Шлях до встановленого APK (для копії перед оновленням) або null. */
    public fun apkPath(packageName: String): String?
}

public data class InstallResult(val success: Boolean, val output: String)

/** Тихе встановлення (`su 0 pm install -r`) і запасний шлях (системний діалог). */
public interface Installer {
    public fun install(apk: File, allowDowngrade: Boolean): InstallResult

    /** Спосіб c (Р7.5): системний діалог встановлення. Повертає, чи вдалося його показати. */
    public fun installInteractively(apk: File): Boolean
}

/** Стан агента, що переживає перезапуск. */
public interface UpdateStore {
    public var channel: OtaChannel
    public var pending: PendingInstall?
    public var badVersions: Set<Int>

    /** versionCode, від якого прийшов останній сигнал «здоровий». */
    public var healthyVersionCode: Int?
}

public class InMemoryUpdateStore(override var channel: OtaChannel = OtaChannel.Stable) : UpdateStore {
    override var pending: PendingInstall? = null
    override var badVersions: Set<Int> = emptySet()
    override var healthyVersionCode: Int? = null
}

public data class EngineConfig(
    val repo: String,
    /** null — у збірці немає ключа маніфесту, OTA вимкнено. */
    val verifier: ManifestVerifier?,
    val appPackage: String,
    val updaterPackage: String,
    val updaterVersionCode: Int,
    val dbVersion: Int = 0,
    /** Тека для завантажень (лише агента). */
    val workDir: File,
)

/** Результат перевірки для сторінки агента. */
public enum class CheckOutcome { DISABLED, ERROR, UP_TO_DATE, DEFERRED, REJECTED, INSTALLED, INSTALL_FAILED, INTERACTIVE }

/**
 * Один прохід OTA (ADR 0001, Р7.2–Р7.7) без Android: маніфест → підпис → канал → рішення →
 * завантаження → sha256 → гейт ще раз → копія попереднього APK → встановлення; і перевірка здоров'я.
 * Спершу :app, потім сам агент (його встановлення завершує наш процес).
 */
public class UpdateEngine(
    private val config: EngineConfig,
    private val http: OtaHttp,
    private val packages: Packages,
    private val installer: Installer,
    private val store: UpdateStore,
    private val gate: () -> TreadmillGate,
    private val clock: () -> Long = System::currentTimeMillis,
    private val freeBytes: () -> Long = { config.workDir.usableSpace },
    /** Перед встановленням :app (Р7.6: prepareForUpdate сервісу). */
    private val beforeInstall: (packageName: String) -> Unit = {},
    private val log: (String) -> Unit,
) {
    public fun check(userConfirmed: Boolean = false): CheckOutcome {
        val verifier = config.verifier ?: run {
            log("OTA вимкнено: у збірці немає ключа маніфесту")
            return CheckOutcome.DISABLED
        }
        val channel = store.channel
        val manifest = try {
            val bytes = http.get(channel.manifestUrl(config.repo), UpdateManifest.MAX_BYTES)
            val sig = http.get(channel.signatureUrl(config.repo), MAX_SIGNATURE_BYTES)
            verifier.verifyAndParse(bytes, sig)
        } catch (e: IOException) {
            log("маніфест недоступний (${channel.name}): ${e.message}")
            return CheckOutcome.ERROR
        } catch (e: ManifestException) {
            log("маніфест відхилено: ${e.message}")
            return CheckOutcome.REJECTED
        }
        channel.accepts(config.repo, manifest)?.let {
            log("маніфест відхилено: $it")
            return CheckOutcome.REJECTED
        }
        log("маніфест ${manifest.tag}: ${manifest.versionName} (${manifest.versionCode})")
        var gateState = gate()
        var result = CheckOutcome.UP_TO_DATE
        for ((role, pkg) in listOf(ROLE_APP to config.appPackage, ROLE_UPDATER to config.updaterPackage)) {
            val outcome = handleRole(manifest, role, pkg, channel, gateState, userConfirmed) { gateState = gate(); gateState }
            if (outcome != CheckOutcome.UP_TO_DATE) result = outcome
            if (outcome != CheckOutcome.UP_TO_DATE && outcome != CheckOutcome.INSTALLED) break
        }
        return result
    }

    private fun handleRole(
        manifest: UpdateManifest,
        role: String,
        pkg: String,
        channel: OtaChannel,
        gateNow: TreadmillGate,
        userConfirmed: Boolean,
        regate: () -> TreadmillGate,
    ): CheckOutcome {
        if (manifest.asset(role) == null && role == ROLE_UPDATER) return CheckOutcome.UP_TO_DATE
        val installed = InstalledState(
            versionCode = packages.versionCode(pkg),
            updaterVersionCode = config.updaterVersionCode,
            dbVersion = config.dbVersion,
            badVersions = if (role == ROLE_APP) store.badVersions else emptySet(),
            freeBytes = freeBytes(),
        )
        val asset = when (val d = UpdatePolicy.decide(manifest, role, pkg, installed, channel, gateNow, userConfirmed)) {
            UpdateDecision.UpToDate -> return CheckOutcome.UP_TO_DATE
            is UpdateDecision.Deferred -> {
                log("$role: відкладено — ${d.reason}")
                return CheckOutcome.DEFERRED
            }
            is UpdateDecision.Rejected -> {
                log("$role: відхилено — ${d.reason}")
                return CheckOutcome.REJECTED
            }
            is UpdateDecision.Install -> d.asset
        }
        config.workDir.mkdirs()
        val target = File(config.workDir, asset.name)
        val part = File(config.workDir, asset.name + ".part")
        try {
            part.delete()
            http.download(channel.assetUrl(config.repo, manifest, asset), part, asset.size)
            val ok = part.inputStream().use { ManifestVerifier.matches(asset, part.length(), it) }
            if (!ok) {
                part.delete()
                log("$role: sha256/розмір не збігаються з маніфестом — файл видалено")
                return CheckOutcome.REJECTED
            }
            if (!part.renameTo(target)) throw IOException("не вдалося перейменувати ${part.name}")
        } catch (e: IOException) {
            part.delete()
            log("$role: завантаження не вдалося: ${e.message}")
            return CheckOutcome.ERROR
        }
        // Гейт — ще раз безпосередньо перед встановленням (Р7.4).
        val again = UpdatePolicy.decide(manifest, role, pkg, installed, channel, regate(), userConfirmed)
        if (again !is UpdateDecision.Install) {
            log("$role: перед встановленням — ${(again as? UpdateDecision.Deferred)?.reason ?: again}")
            return CheckOutcome.DEFERRED
        }
        if (role == ROLE_APP) {
            val previous = savePrevious(pkg)
            store.pending = PendingInstall(pkg, manifest.versionCode, installed.versionCode, previous?.path, clock())
            store.healthyVersionCode = null
            beforeInstall(pkg)
        }
        log("$role: встановлюю ${manifest.versionName} (${manifest.versionCode})")
        val r = installer.install(target, allowDowngrade = false)
        if (r.success) {
            log("$role: встановлено")
            return CheckOutcome.INSTALLED
        }
        log("$role: pm install не вдався: ${r.output.trim().take(MAX_LOG_OUTPUT)}")
        if (role == ROLE_APP) store.pending = null
        return if (installer.installInteractively(target)) {
            log("$role: показано системний діалог встановлення")
            CheckOutcome.INTERACTIVE
        } else {
            CheckOutcome.INSTALL_FAILED
        }
    }

    private fun savePrevious(pkg: String): File? {
        val src = packages.apkPath(pkg)?.let(::File)?.takeIf { it.isFile } ?: return null
        val dst = File(config.workDir, PREVIOUS_APK)
        return try {
            src.copyTo(dst, overwrite = true)
            dst
        } catch (e: IOException) {
            log("не вдалося зберегти попередній APK: ${e.message}")
            null
        }
    }

    /** Сигнал «здоровий» від :app. */
    public fun onHealthy(versionCode: Int) {
        store.healthyVersionCode = versionCode
        evaluateHealth()
    }

    /** Перевірка здоров'я після встановлення :app (Р7.7); викликати за таймером і при старті агента. */
    public fun evaluateHealth(): HealthVerdict? {
        val pending = store.pending ?: return null
        val verdict = HealthCheck.evaluate(pending, clock(), store.healthyVersionCode, packages.versionCode(pending.packageName))
        when (verdict) {
            HealthVerdict.Waiting -> Unit
            HealthVerdict.Healthy -> {
                log("версія ${pending.newVersionCode} здорова")
                store.pending = null
            }
            is HealthVerdict.NotInstalled -> {
                log("оновлення не відбулося: ${verdict.reason}")
                store.pending = null
            }
            is HealthVerdict.RollBack -> {
                log("відкат з ${verdict.badVersionCode}: ${verdict.reason}")
                store.badVersions = store.badVersions + verdict.badVersionCode
                store.pending = null
                val r = installer.install(File(verdict.apkPath), allowDowngrade = true)
                log(if (r.success) "відкат виконано" else "відкат не вдався: ${r.output.trim().take(MAX_LOG_OUTPUT)}")
            }
            is HealthVerdict.CannotRollBack -> {
                log("версія ${verdict.badVersionCode} погана (${verdict.reason}), але попереднього APK немає — потрібен adb")
                store.badVersions = store.badVersions + verdict.badVersionCode
                store.pending = null
            }
        }
        return verdict
    }

    /** Новий старт :app без сигналу здоров'я (для виявлення циклу падінь). */
    public fun onAppStartedWithoutHealth() {
        store.pending?.let { store.pending = it.copy(startsWithoutHealth = it.startsWithoutHealth + 1) }
    }

    /** Ручний відкат зі сторінки агента. */
    public fun rollBackManually(): Boolean {
        val f = File(config.workDir, PREVIOUS_APK)
        if (!f.isFile) {
            log("ручний відкат: попереднього APK немає")
            return false
        }
        packages.versionCode(config.appPackage)?.let { store.badVersions = store.badVersions + it }
        store.pending = null
        val r = installer.install(f, allowDowngrade = true)
        log(if (r.success) "ручний відкат виконано" else "ручний відкат не вдався: ${r.output.trim().take(MAX_LOG_OUTPUT)}")
        return r.success
    }

    public companion object {
        public const val ROLE_APP: String = "app"
        public const val ROLE_UPDATER: String = "updater"
        public const val PREVIOUS_APK: String = "previous-app.apk"
        private const val MAX_SIGNATURE_BYTES = 1024
        private const val MAX_LOG_OUTPUT = 300
    }
}
