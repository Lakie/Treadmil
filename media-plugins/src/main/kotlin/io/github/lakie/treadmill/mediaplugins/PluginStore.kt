package io.github.lakie.treadmill.mediaplugins

import io.github.lakie.treadmill.usbmedia.MediaFilter
import io.github.lakie.treadmill.usbmedia.MediaKind
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import java.io.File
import java.util.Locale

/** Встановлений плагін. */
public data class InstalledPlugin(
    val manifest: PluginManifest,
    val dir: File,
    val fingerprint: String,
    val archiveSha256: String,
    val enabled: Boolean,
    val failures: Int,
    val disabledReason: String?,
) {
    val id: String get() = manifest.id
}

/** Рядкове сховище (у :app — приватні prefs). */
public interface StringStore {
    public fun get(key: String): String?
    public fun put(key: String, value: String?)
    public fun keys(): Set<String>
}

/**
 * Плагіни на диску й їхній облік:
 * - файли — у `root/<id>/` (приватний каталог застосунку; права виставляє Android-шар);
 * - TOFU: відбиток ключа, який людина підтвердила при першому встановленні; оновлення — лише тим
 *   самим ключем (видалення забуває відбиток лише за явним «Забути ключ»);
 * - перед кожним завантаженням — перевірка SHA-256 усіх файлів ([verifyFiles]);
 * - три збої поспіль — плагін вимикається з поясненням.
 */
public class PluginStore(private val root: File, private val store: StringStore) {
    public sealed class InstallCheck {
        /** Новий плагін: людина має підтвердити відбиток. */
        public data class New(val plugin: VerifiedPlugin) : InstallCheck()

        /** Оновлення тим самим ключем (або той самий файл). */
        public data class Update(val plugin: VerifiedPlugin, val from: InstalledPlugin?) : InstallCheck()

        public data class Rejected(val reason: String) : InstallCheck()
    }

    /** Що буде, якщо встановити цей перевірений архів. */
    public fun check(p: VerifiedPlugin, deviceAbis: List<String>): InstallCheck {
        if (p.manifest.abiFor(deviceAbis) == null) {
            return InstallCheck.Rejected("Плагін зібрано під ${p.manifest.abis.joinToString()}, а консоль — ${deviceAbis.joinToString()}. Несумісний.")
        }
        val known = store.get(KEY_FP + p.manifest.id) ?: return InstallCheck.New(p)
        if (known != p.fingerprint) {
            return InstallCheck.Rejected(
                "Плагін «${p.manifest.name}» підписано іншим ключем, ніж під час першого встановлення. " +
                    "Оновлення відхилено. Якщо ключ змінився навмисно — спершу видаліть плагін і забудьте ключ.",
            )
        }
        val cur = get(p.manifest.id)
        if (cur != null && p.manifest.versionCode < cur.manifest.versionCode) {
            return InstallCheck.Rejected("Встановлено новішу версію (${cur.manifest.version}).")
        }
        return InstallCheck.Update(p, cur)
    }

    /** Встановити після підтвердження людини. Відбиток запам'ятовується (TOFU). */
    public fun install(p: VerifiedPlugin, deviceAbis: List<String>): InstalledPlugin {
        when (val c = check(p, deviceAbis)) {
            is InstallCheck.Rejected -> throw PluginException(c.reason)
            else -> Unit
        }
        val id = p.manifest.id
        val dir = File(root, id)
        val tmp = File(root, ".$id.new")
        tmp.deleteRecursively()
        root.mkdirs()
        if (!p.dir.renameTo(tmp)) {
            // Інша файлова система: копія, потім прибирання тимчасового каталогу.
            if (!p.dir.copyRecursively(tmp, overwrite = true)) throw PluginException("не вдалося записати плагін")
            p.discard()
        }
        dir.deleteRecursively()
        if (!tmp.renameTo(dir)) throw PluginException("не вдалося записати плагін")
        store.put(KEY_FP + id, p.fingerprint)
        store.put(KEY_SHA + id, p.archiveSha256)
        store.put(KEY_FAIL + id, null)
        store.put(KEY_OFF + id, null)
        return get(id)!!
    }

    public fun uninstall(id: String, forgetKey: Boolean = false) {
        File(root, id).deleteRecursively()
        store.put(KEY_SHA + id, null)
        store.put(KEY_FAIL + id, null)
        store.put(KEY_OFF + id, null)
        if (forgetKey) store.put(KEY_FP + id, null)
        priorities().filterValues { it == id }.keys.forEach { setPriority(it, null) }
    }

    public fun list(): List<InstalledPlugin> = root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
        .mapNotNull { get(it.name) }.sortedBy { it.manifest.name.lowercase(Locale.ROOT) }

    public fun get(id: String): InstalledPlugin? {
        val dir = File(root, id)
        val mf = File(dir, PluginFormat.MANIFEST)
        if (!mf.isFile) return null
        val manifest = try {
            PluginManifest.parse(mf.readText())
        } catch (_: PluginException) {
            return null
        }
        if (manifest.id != id) return null
        val fp = store.get(KEY_FP + id) ?: return null
        val off = store.get(KEY_OFF + id)
        return InstalledPlugin(manifest, dir, fp, store.get(KEY_SHA + id).orEmpty(), off == null, store.get(KEY_FAIL + id)?.toIntOrNull() ?: 0, off)
    }

    /**
     * Перед кожним завантаженням: підпис маніфесту тим самим ключем (TOFU) і SHA-256 кожного файлу.
     * @return null — усе гаразд, інакше причина (плагін не завантажуємо).
     */
    public fun verifyFiles(p: InstalledPlugin): String? {
        val dir = p.dir
        return try {
            val manifestBytes = File(dir, PluginFormat.MANIFEST).readBytes()
            val key = PluginArchive.publicKey(File(dir, PluginFormat.PUBLIC_KEY).readText())
            if (PluginArchive.fingerprint(key) != p.fingerprint) return "ключ підпису на диску змінено"
            if (!PluginArchive.verifySignature(key, manifestBytes, File(dir, PluginFormat.SIGNATURE).readText())) return "підпис маніфесту не збігається"
            for ((path, hash) in p.manifest.files) {
                val f = File(dir, path)
                if (!f.isFile) return "немає файлу $path"
                if (f.length() != p.manifest.sizes[path]) return "файл $path змінено"
                if (PluginArchive.sha256(f) != hash) return "файл $path змінено"
            }
            null
        } catch (e: Exception) {
            "файли плагіна не читаються (${e.javaClass.simpleName})"
        }
    }

    public fun setEnabled(id: String, on: Boolean, reason: String? = null) {
        store.put(KEY_OFF + id, if (on) null else (reason ?: "вимкнено вручну"))
        if (on) store.put(KEY_FAIL + id, null)
    }

    /** Збій сеансу (смерть процесу, зависання, не завантажився). @return true — плагін щойно вимкнено. */
    public fun recordFailure(id: String): Boolean {
        val n = (store.get(KEY_FAIL + id)?.toIntOrNull() ?: 0) + 1
        store.put(KEY_FAIL + id, n.toString())
        if (n >= MAX_FAILURES) {
            setEnabled(id, false, "вимкнено після $n збоїв поспіль")
            store.put(KEY_FAIL + id, n.toString())
            return true
        }
        return false
    }

    /** Вдале відтворення скидає лічильник «поспіль». */
    public fun recordSuccess(id: String) {
        store.put(KEY_FAIL + id, null)
    }

    // ---- пріоритети: розширення → id плагіна ----

    public fun priority(extension: String): String? = store.get(KEY_PRIO + extension.lowercase(Locale.ROOT))

    public fun setPriority(extension: String, id: String?) {
        store.put(KEY_PRIO + extension.lowercase(Locale.ROOT), id)
    }

    public fun priorities(): Map<String, String> = store.keys().filter { it.startsWith(KEY_PRIO) }.associate { it.removePrefix(KEY_PRIO) to store.get(it).orEmpty() }

    public companion object {
        public const val MAX_FAILURES: Int = 3
        private const val KEY_FP = "plugin.fp."
        private const val KEY_SHA = "plugin.sha."
        private const val KEY_FAIL = "plugin.fail."
        private const val KEY_OFF = "plugin.off."
        private const val KEY_PRIO = "plugin.prio."
    }
}

/** Вибір рушія для файлу. */
public sealed class EngineChoice {
    public object Builtin : EngineChoice()
    public data class Plugin(val plugin: InstalledPlugin) : EngineChoice()
    public data class Unsupported(val message: String) : EngineChoice()
}

/**
 * Вбудований рушій (Apache, MediaPlayer) — за замовчуванням. Плагін — якщо його вибрано в
 * пріоритетах для розширення, якщо вбудований не знає розширення або вже не зміг відтворити файл.
 * Вимкнені плагіни не беруться.
 */
public object EngineChooser {
    public fun choose(fileName: String, plugins: List<InstalledPlugin>, priorityId: String? = null, builtinFailed: Boolean = false, exclude: Set<String> = emptySet()): EngineChoice {
        val capable = plugins.filter { it.enabled && it.id !in exclude && it.manifest.kindOf(fileName) != null }
        if (priorityId != null) capable.firstOrNull { it.id == priorityId }?.let { return EngineChoice.Plugin(it) }
        if (MediaFilter.kindOf(fileName) != null && !builtinFailed) return EngineChoice.Builtin
        capable.firstOrNull()?.let { return EngineChoice.Plugin(it) }
        return EngineChoice.Unsupported(
            if (builtinFailed) "«$fileName» не відтворюється, а плагіна для цього формату немає."
            else "Формат «$fileName» не підтримується, плагіна для нього не встановлено.",
        )
    }

    /** Що показувати в броузері: вбудовані формати плюс оголошені ввімкненими плагінами. */
    public fun kindOf(fileName: String, plugins: List<InstalledPlugin>): MediaKind? =
        MediaFilter.kindOf(fileName) ?: plugins.filter { it.enabled }.firstNotNullOfOrNull { it.manifest.kindOf(fileName) }
}

/**
 * Сеанс із плагіном в ізольованому процесі: стан і сторож часу. Виклики до процесу плагіна
 * oneway (крім load — його Android-шар робить з таймаутом поза головним потоком), тож консоль
 * ніколи не чекає; зависання ловить [check]:
 * - від open до READY — [prepareTimeoutMs];
 * - під час програвання — прогрес хоча б раз на [progressTimeoutMs];
 * - play/pause без відповіді станом — [commandTimeoutMs];
 * - повернення в PREPARING (буферизація) після READY/PLAYING — [bufferTimeoutMs].
 * Смерть процесу ([died]) — помилка з назвою плагіна; консоль працює далі.
 */
public class PluginSessionState(
    private val pluginName: String,
    private val clock: () -> Long,
    private val prepareTimeoutMs: Long = 15_000,
    private val progressTimeoutMs: Long = 10_000,
    private val commandTimeoutMs: Long = 5_000,
    private val bufferTimeoutMs: Long = 30_000,
) {
    public var state: PlayerState = PlayerState()
        private set

    /** Сеанс дійшов до PLAYING — для лічильника збоїв це успіх. */
    public var reachedPlaying: Boolean = false
        private set

    /** Помилка через збій плагіна (смерть, зависання), а не через файл. */
    public var pluginFault: Boolean = false
        private set

    private var deadline = Long.MAX_VALUE
    private var deadlineWhat = ""
    private var lastProgressAt = 0L

    public val isFinished: Boolean get() = state.status == PlayerStatus.ERROR

    public fun opened(title: String) {
        state = PlayerState(PlayerStatus.PREPARING, title = title)
        arm(prepareTimeoutMs, "не відкрив файл")
    }

    public fun commandSent() {
        if (isFinished) return
        if (deadline == Long.MAX_VALUE) arm(commandTimeoutMs, "не відповідає на команду")
    }

    public fun onState(code: Int) {
        if (isFinished) return
        val status = when (code) {
            PluginFormat.STATE_IDLE -> PlayerStatus.IDLE
            PluginFormat.STATE_PREPARING -> PlayerStatus.PREPARING
            PluginFormat.STATE_READY -> PlayerStatus.READY
            PluginFormat.STATE_PLAYING -> PlayerStatus.PLAYING
            PluginFormat.STATE_PAUSED -> PlayerStatus.PAUSED
            PluginFormat.STATE_COMPLETED -> PlayerStatus.COMPLETED
            PluginFormat.STATE_ERROR -> return fail("«${state.title.orEmpty()}»: плагін «$pluginName» не відтворив файл.", fault = false)
            else -> return
        }
        val prev = state.status
        state = state.copy(status = status)
        when (status) {
            // Повтор PREPARING не продовжує дедлайн; новий вхід (буферизація) — власний дедлайн.
            PlayerStatus.PREPARING -> if (prev != PlayerStatus.PREPARING) arm(bufferTimeoutMs, "не відповідає (буферизація)")
            PlayerStatus.PLAYING -> {
                disarm()
                reachedPlaying = true
                lastProgressAt = clock()
            }
            else -> disarm()
        }
    }

    public fun onProgress(positionMs: Long, durationMs: Long) {
        if (isFinished) return
        lastProgressAt = clock()
        state = state.copy(positionMs = positionMs.coerceAtLeast(0), durationMs = durationMs.coerceAtLeast(0))
    }

    public fun onMetadata(title: String?) {
        if (isFinished || title.isNullOrBlank()) return
        state = state.copy(title = title.take(200))
    }

    public fun onError(message: String?) {
        fail("Плагін «$pluginName»: " + (message?.take(300)?.takeIf { it.isNotBlank() } ?: "помилка відтворення."), fault = false)
    }

    /** Не завантажився чи не під'єднався: збій плагіна. */
    public fun failed(message: String) {
        fail(message, fault = true)
    }

    /** binderDied / onServiceDisconnected. */
    public fun died() {
        if (isFinished) return
        fail("Плагін «$pluginName» припинив роботу. Консоль і доріжка працюють як звичайно.", fault = true)
    }

    /** Раз на секунду. @return true — стала помилка. */
    public fun check(): Boolean {
        if (isFinished) return false
        val now = clock()
        if (now >= deadline) {
            fail("Плагін «$pluginName» $deadlineWhat (час вичерпано).", fault = true)
            return true
        }
        if (state.status == PlayerStatus.PLAYING && now - lastProgressAt >= progressTimeoutMs) {
            fail("Плагін «$pluginName» не відповідає.", fault = true)
            return true
        }
        return false
    }

    private fun arm(ms: Long, what: String) {
        deadline = clock() + ms
        deadlineWhat = what
    }

    private fun disarm() {
        deadline = Long.MAX_VALUE
    }

    private fun fail(message: String, fault: Boolean) {
        if (isFinished) return
        disarm()
        pluginFault = fault
        state = state.copy(status = PlayerStatus.ERROR, error = message)
    }
}

/**
 * Межа частоти колбеків від плагіна (binder-потік → головний). Усі вікна ковзні (остання секунда).
 * - `onProgress` — не частіше ніж раз на [minProgressMs]; `onProgress`/`onMetadata` разом — ≤ [maxPerSecond]/с.
 * - `onState` — окрема межа ≤ [maxStatesPerSecond]/с, щоб відкинутий COMPLETED/ERROR не губився
 *   через зливу прогресу. Повтор уже доставленого стану відкидається (крім відповіді на команду).
 *   Стан понад межу не губиться: запам'ятовується **останній** ([takePending]) і доставляється,
 *   щойно вікно звільниться (coalescing — проміжні стани зливи пропадають, підсумковий — ні).
 * - `onError` — одна на зміну стану.
 */
public class CallbackRate(
    private val minProgressMs: Long = 200,
    private val maxPerSecond: Int = 50,
    private val maxStatesPerSecond: Int = 10,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var lastProgress = Long.MIN_VALUE / 2
    private val general = ArrayDeque<Long>()
    private val states = ArrayDeque<Long>()
    private var lastState = Int.MIN_VALUE
    private var pending: Int? = null
    private var errorSent = false

    @Synchronized
    public fun allow(nowMs: Long, progress: Boolean): Boolean {
        if (progress && nowMs - lastProgress < minProgressMs) return false
        if (!take(general, maxPerSecond, nowMs)) return false
        if (progress) lastProgress = nowMs
        return true
    }

    /** `onState`: false — не доставляти зараз (повтор або понад межу; останній чекає в [takePending]). */
    @Synchronized
    public fun allowState(state: Int, nowMs: Long = clock()): Boolean {
        if (state == lastState) {
            pending = null // підсумковий стан уже доставлено
            return false
        }
        if (!take(states, maxStatesPerSecond, nowMs)) {
            pending = state
            return false
        }
        accepted(state)
        return true
    }

    public val hasPending: Boolean
        @Synchronized get() = pending != null

    /** Відкладений останній стан, якщо межа вже дозволяє (викликати періодично). */
    @Synchronized
    public fun takePending(nowMs: Long = clock()): Int? {
        val st = pending ?: return null
        if (!take(states, maxStatesPerSecond, nowMs)) return null
        accepted(st)
        return st
    }

    /** Консоль надіслала команду: відповідь тим самим станом (play під час PLAYING) має пройти. */
    @Synchronized
    public fun commandSent() {
        lastState = Int.MIN_VALUE
    }

    /** `onError`: одна на зміну стану. */
    @Synchronized
    public fun allowError(): Boolean {
        if (errorSent) return false
        errorSent = true
        return true
    }

    private fun accepted(state: Int) {
        lastState = state
        pending = null
        errorSent = false
    }

    /** Ковзне вікно 1 с: прибрати старі позначки, додати нову, якщо є місце. */
    private fun take(window: ArrayDeque<Long>, max: Int, nowMs: Long): Boolean {
        while (window.isNotEmpty() && nowMs - window.first() >= 1_000) window.removeFirst()
        if (window.size >= max) return false
        window.addLast(nowMs)
        return true
    }
}
