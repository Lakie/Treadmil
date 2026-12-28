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

/**
 * Вільне місце для OTA. `File.usableSpace` неіснуючого каталогу — 0 (так OTA назавжди
 * відкладалась з «мало місця: 0 байтів» на свіжому встановленні, R804, 27.12.2026), тож спершу
 * створюємо каталог, а якщо не вийшло — міряємо найближчий наявний батьківський.
 */
public object FreeSpace {
    public fun of(dir: File): Long {
        dir.mkdirs()
        var d: File? = dir.absoluteFile
        while (d != null && !d.isDirectory) d = d.parentFile
        return d?.usableSpace ?: 0L
    }
}

public data class InstallResult(val success: Boolean, val output: String)

/**
 * Встановлення APK (Р7.5). Основний спосіб на R804 — **c**: системний діалог, лише за дією людини,
 * коли полотно стоїть. Тихий спосіб (a — `su 0 pm install`, b — priv-app) лише якщо [silentAvailable].
 */
public interface Installer {
    /**
     * Чи є тихе встановлення. На R804 `su 0` з uid застосунку заборонено (П7 = FAIL, 27.12.2026),
     * тож за замовчуванням ні; тихий шлях вмикається окремим рішенням (спосіб b).
     */
    public fun silentAvailable(): Boolean = true

    /**
     * Чи може тихе встановлення знизити версію (відкат). Device owner через `PackageInstaller` на
     * Android 6 — ні: публічного прапорця пониження немає.
     */
    public fun canDowngrade(): Boolean = silentAvailable()

    /** Тихе встановлення; лише якщо [silentAvailable]. */
    public fun install(apk: File, allowDowngrade: Boolean): InstallResult

    /** Спосіб c (Р7.5): системний діалог встановлення. Повертає, чи вдалося його показати. */
    public fun installInteractively(apk: File): Boolean
}

/** Що всередині завантаженого APK (Android: `getPackageArchiveInfo` + `GET_SIGNATURES`). */
public data class ApkInfo(val packageName: String, val versionCode: Int, val signerSha256: Set<String>)

public fun interface ApkInspector {
    /** null — файл не APK або не читається. */
    public fun inspect(apk: File): ApkInfo?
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
    /**
     * SHA-256 сертифікатів підпису самого агента. APK з маніфесту мусить мати саме їх
     * (Р7.3 п.1). Порожньо — перевірку сертифіката не виконано (лише тести без [ApkInspector]).
     */
    val expectedSigners: Set<String> = emptySet(),
) {
    /** Завантаження — окремо від копії попереднього APK: ім'я активу в маніфесті її не перезапише. */
    val downloadDir: File get() = File(workDir, "downloads")
    val previousApk: File get() = File(File(workDir, "previous"), "app.apk")
}

/** Результат перевірки для сторінки агента. */
public enum class CheckOutcome {
    DISABLED, ERROR, UP_TO_DATE, DEFERRED, REJECTED, INSTALLED, INSTALL_FAILED, INTERACTIVE,

    /** Збірку завантажено й перевірено; встановлення — системним діалогом за кнопкою людини (спосіб c). */
    AWAITING_USER,
}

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
    private val freeBytes: () -> Long = { FreeSpace.of(config.workDir) },
    /**
     * Перед встановленням :app (Р7.6): `ITreadmill.prepareForUpdate()` — сервіс перевіряє спокій
     * сам і закриває порт без STOP. `false` — сервіс відмовив (доріжка не в спокої): відкладаємо.
     */
    private val beforeInstall: (packageName: String) -> Boolean = { true },
    private val log: (String) -> Unit,
    /** Перевірка вмісту APK перед встановленням; null — без перевірки (лише тести). */
    private val inspector: ApkInspector? = null,
    /**
     * Почалося очікування «здоровий» для :app — запланувати перевірку здоров'я. Викликається
     * ДО `pm install`, бо встановлення може зупинити процес агента.
     */
    private val onHealthWatchStarted: () -> Unit = {},
) {
    /**
     * @param userConfirmed людина підтвердила «доріжка стоїть»;
     * @param allowInteractive дозволено показати системний діалог встановлення, якщо `pm` не
     *   вдався — **лише** за явною дією на сторінці агента (з розкладу діалог міг би з'явитися
     *   під час тренування в обхід гейту).
     */
    public fun check(userConfirmed: Boolean = false, allowInteractive: Boolean = false): CheckOutcome = run(userConfirmed, allowInteractive, null)

    /**
     * Автооновлення без людини (`docs/dev/auto-update.md`): лише тихим способом і лише коли [auto]
     * дозволяє — перед завантаженням і ще раз безпосередньо перед встановленням (зі свіжим гейтом).
     * Системного діалогу не буває.
     */
    public fun checkAuto(auto: (TreadmillGate) -> AutoDecision): CheckOutcome {
        if (!installer.silentAvailable()) {
            log("автооновлення: тихого встановлення немає — лише вручну")
            return CheckOutcome.DEFERRED
        }
        return run(userConfirmed = true, allowInteractive = false, auto = auto)
    }

    private fun run(userConfirmed: Boolean, allowInteractive: Boolean, auto: ((TreadmillGate) -> AutoDecision)?): CheckOutcome {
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
        // Гейт (а з ним, можливо, зонд порту агентом) — лише коли є кандидат на встановлення,
        // а не на кожну планову перевірку (R804: агент відкривав ttyS3 кожні 5 хв).
        var gateState: TreadmillGate? = null
        var result = CheckOutcome.UP_TO_DATE
        var appInstalled = false
        for ((role, pkg) in listOf(ROLE_APP to config.appPackage, ROLE_UPDATER to config.updaterPackage)) {
            val outcome = handleRole(manifest, role, pkg, channel, { gateState ?: gate().also { gateState = it } }, userConfirmed, allowInteractive, auto) {
                gate().also { gateState = it }
            }
            if (role == ROLE_APP && outcome == CheckOutcome.INSTALLED) appInstalled = true
            if (outcome != CheckOutcome.UP_TO_DATE) result = outcome
            if (outcome != CheckOutcome.UP_TO_DATE && outcome != CheckOutcome.INSTALLED) break
        }
        // Встановлення :app не губиться в результаті, хоч би що сталося з роллю updater.
        return if (appInstalled) CheckOutcome.INSTALLED else result
    }

    private fun handleRole(
        manifest: UpdateManifest,
        role: String,
        pkg: String,
        channel: OtaChannel,
        gateNow: () -> TreadmillGate,
        userConfirmed: Boolean,
        allowInteractive: Boolean,
        auto: ((TreadmillGate) -> AutoDecision)?,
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
        // Спершу без гейту: «актуально» чи «відхилено» не залежать від стану доріжки.
        val silent = installer.silentAvailable()
        val prelim = UpdatePolicy.decide(manifest, role, pkg, installed, channel, TreadmillGate.SAFE_IDLE, userConfirmed = true)
        if (prelim !is UpdateDecision.Install && prelim !is UpdateDecision.Deferred) {
            if (prelim is UpdateDecision.Rejected) log("$role: відхилено — ${prelim.reason}")
            return if (prelim == UpdateDecision.UpToDate) CheckOutcome.UP_TO_DATE else CheckOutcome.REJECTED
        }
        // Спосіб c з розкладу лише готує файл — гейт не потрібен, порт не чіпаємо.
        val decision = if (!silent && !allowInteractive) prelim else UpdatePolicy.decide(manifest, role, pkg, installed, channel, gateNow(), userConfirmed)
        val asset = when (val d = decision) {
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
        if (auto != null) autoPostponed(role, auto(gateNow()))?.let { return it }
        val dir = config.downloadDir
        dir.mkdirs()
        val target = File(dir, asset.name)
        val part = File(dir, asset.name + ".part")
        try {
            // Уже завантажений і перевірений файл (наприклад, чекає кнопки людини) — не качаємо вдруге.
            val cached = target.isFile && target.inputStream().use { ManifestVerifier.matches(asset, target.length(), it) }
            if (cached) {
                log("$role: файл ${asset.name} уже завантажено (sha256 збігається)")
            } else {
                target.delete()
                part.delete()
                http.download(channel.assetUrl(config.repo, manifest, asset), part, asset.size)
                val ok = part.inputStream().use { ManifestVerifier.matches(asset, part.length(), it) }
                if (!ok) {
                    part.delete()
                    log("$role: sha256/розмір не збігаються з маніфестом — файл видалено")
                    return CheckOutcome.REJECTED
                }
                if (!part.renameTo(target)) throw IOException("не вдалося перейменувати ${part.name}")
            }
            apkMismatch(target, pkg, manifest.versionCode)?.let {
                target.delete()
                log("$role: APK не відповідає маніфесту — $it; файл видалено")
                return CheckOutcome.REJECTED
            }
        } catch (e: IOException) {
            part.delete()
            log("$role: завантаження не вдалося: ${e.message}")
            return CheckOutcome.ERROR
        }
        // Спосіб c: без людини нічого не встановлюємо і лінк не закриваємо — лише готуємо файл.
        if (!silent && !allowInteractive) {
            log("$role: ${manifest.versionName} готово — натисніть «Встановити (доріжка стоїть)» на сторінці агента")
            return CheckOutcome.AWAITING_USER
        }
        // Гейт — ще раз безпосередньо перед встановленням (Р7.4).
        val gateAgain = regate()
        val again = UpdatePolicy.decide(manifest, role, pkg, installed, channel, gateAgain, userConfirmed)
        if (again !is UpdateDecision.Install) {
            log("$role: перед встановленням — ${(again as? UpdateDecision.Deferred)?.reason ?: again}")
            return CheckOutcome.DEFERRED
        }
        // Автооновлення: усі умови ще раз — щось могло змінитися за час завантаження.
        if (auto != null) autoPostponed(role, auto(gateAgain), beforeInstall = true)?.let { return it }
        if (!silent) {
            // Спосіб c: prepareForUpdate НЕ викликаємо. Діалог може висіти скільки завгодно, а
            // консоль має бачити полотно до самого встановлення; установник і так зупиняє процеси
            // без STOP. Гейт перевіряє ще раз активність діалогу безпосередньо перед його показом.
            if (role == ROLE_APP) {
                val previous = savePrevious(pkg)
                store.pending = PendingInstall(pkg, manifest.versionCode, installed.versionCode, previous?.path, clock())
                store.healthyVersionCode = null
                onHealthWatchStarted()
            }
            return if (installer.installInteractively(target)) {
                log("$role: відкриваю системний діалог встановлення ${manifest.versionName} (${manifest.versionCode})")
                CheckOutcome.INTERACTIVE
            } else {
                log("$role: системний діалог встановлення не відкрився")
                if (role == ROLE_APP) store.pending = null
                CheckOutcome.INSTALL_FAILED
            }
        }
        if (role == ROLE_APP) {
            val previous = savePrevious(pkg)
            if (!beforeInstall(pkg)) {
                log("$role: сервіс доріжки відмовив у prepareForUpdate — відкладено")
                return CheckOutcome.DEFERRED
            }
            store.pending = PendingInstall(pkg, manifest.versionCode, installed.versionCode, previous?.path, clock())
            store.healthyVersionCode = null
            onHealthWatchStarted()
        }
        log("$role: встановлюю ${manifest.versionName} (${manifest.versionCode})")
        val r = installer.install(target, allowDowngrade = false)
        if (r.success) {
            log("$role: встановлено")
            return CheckOutcome.INSTALLED
        }
        log("$role: pm install не вдався: ${r.output.trim().take(MAX_LOG_OUTPUT)}")
        if (role == ROLE_APP) store.pending = null
        if (!allowInteractive) {
            log("$role: системний діалог встановлення — лише кнопкою на сторінці агента")
            return CheckOutcome.INSTALL_FAILED
        }
        return if (installer.installInteractively(target)) {
            log("$role: показано системний діалог встановлення")
            CheckOutcome.INTERACTIVE
        } else {
            CheckOutcome.INSTALL_FAILED
        }
    }

    private fun autoPostponed(role: String, d: AutoDecision, beforeInstall: Boolean = false): CheckOutcome? {
        if (d !is AutoDecision.Postponed) return null
        log("$role: автооновлення відкладено${if (beforeInstall) " перед встановленням" else ""} — ${d.reason}")
        return CheckOutcome.DEFERRED
    }

    /** Р7.3 п.1: пакет, versionCode і сертифікат усередині APK. null — усе збігається. */
    private fun apkMismatch(apk: File, pkg: String, versionCode: Int): String? {
        val inspector = inspector ?: return null
        val info = inspector.inspect(apk) ?: return "не вдалося прочитати APK"
        return when {
            info.packageName != pkg -> "пакет ${info.packageName}, очікується $pkg"
            info.versionCode != versionCode -> "versionCode ${info.versionCode}, у маніфесті $versionCode"
            config.expectedSigners.isEmpty() -> "невідомий сертифікат агента"
            info.signerSha256 != config.expectedSigners -> "інший сертифікат підпису"
            else -> null
        }
    }

    private fun savePrevious(pkg: String): File? {
        val src = packages.apkPath(pkg)?.let(::File)?.takeIf { it.isFile } ?: return null
        val dst = config.previousApk
        return try {
            dst.parentFile?.mkdirs()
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
        var pending = store.pending ?: return null
        val now = clock()
        if (now < pending.installedAtMillis) {
            // Годинник пішов назад (планшет без мережі після перезавантаження): відлік — заново.
            pending = pending.copy(installedAtMillis = now)
            store.pending = pending
            log("годинник пішов назад — перевірку здоров'я почато заново")
        }
        val verdict = HealthCheck.evaluate(pending, now, store.healthyVersionCode, packages.versionCode(pending.packageName))
        when (verdict) {
            HealthVerdict.Waiting, is HealthVerdict.RollBackDeferred -> Unit
            HealthVerdict.Healthy -> {
                log("версія ${pending.newVersionCode} здорова")
                store.pending = null
            }
            is HealthVerdict.NotInstalled -> {
                log("оновлення не відбулося: ${verdict.reason}")
                store.pending = null
            }
            is HealthVerdict.RollBack -> {
                store.badVersions = store.badVersions + verdict.badVersionCode
                if (!installer.silentAvailable() || !installer.canDowngrade()) {
                    // Спосіб c: системний діалог не встановлює старішу версію поверх новішої; device
                    // owner (PackageInstaller) на Android 6 теж не знижує версію.
                    store.pending = null
                    log("версія ${verdict.badVersionCode} погана (${verdict.reason}); автоматичний відкат неможливий (Android не знижує версію без adb) — повторно її не ставимо (див. known-debt)")
                    return verdict
                }
                // Відкат — теж встановлення: лише в спокої (Р7.4), інакше відкласти.
                val g = gate()
                if (!(g == TreadmillGate.SAFE_IDLE || (g == TreadmillGate.NO_FRAMES && store.channel is OtaChannel.Dev))) {
                    log("відкат з ${verdict.badVersionCode} відкладено: доріжка $g")
                    return HealthVerdict.RollBackDeferred(verdict.badVersionCode, "доріжка $g")
                }
                store.pending = null
                log("відкат з ${verdict.badVersionCode}: ${verdict.reason}")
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

    /**
     * Результат системного діалогу (спосіб c). Скасовано або помилка — прибрати очікування
     * «здоровий»; встановлено — чекати сигналу від нової версії, як після тихого встановлення.
     */
    public fun onInteractiveResult(installed: Boolean, detail: String) {
        log(if (installed) "системний діалог: встановлено" else "системний діалог: не встановлено ($detail)")
        if (!installed) store.pending = null
    }

    /** Новий старт :app без сигналу здоров'я (для виявлення циклу падінь). */
    public fun onAppStartedWithoutHealth() {
        store.pending?.let { store.pending = it.copy(startsWithoutHealth = it.startsWithoutHealth + 1) }
    }

    /** Ручний відкат зі сторінки агента (людина підтвердила, що доріжка стоїть). */
    public fun rollBackManually(): Boolean {
        val f = config.previousApk
        if (!f.isFile) {
            log("ручний відкат: попереднього APK немає")
            return false
        }
        packages.versionCode(config.appPackage)?.let { store.badVersions = store.badVersions + it }
        store.pending = null
        if (!installer.silentAvailable() || !installer.canDowngrade()) {
            log("ручний відкат неможливий: Android не знижує версію ні системним діалогом, ні PackageInstaller — потрібен adb")
            return false
        }
        val r = installer.install(f, allowDowngrade = true)
        log(if (r.success) "ручний відкат виконано" else "ручний відкат не вдався: ${r.output.trim().take(MAX_LOG_OUTPUT)}")
        return r.success
    }

    public companion object {
        public const val ROLE_APP: String = "app"
        public const val ROLE_UPDATER: String = "updater"
        private const val MAX_SIGNATURE_BYTES = 1024
        private const val MAX_LOG_OUTPUT = 300
    }
}
