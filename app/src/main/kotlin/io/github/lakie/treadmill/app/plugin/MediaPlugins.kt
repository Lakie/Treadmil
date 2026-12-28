package io.github.lakie.treadmill.app.plugin

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.view.Surface
import io.github.lakie.treadmill.app.usb.PlaybackEngine
import io.github.lakie.treadmill.app.usb.PlaybackSession
import io.github.lakie.treadmill.app.usb.UsbVolumes
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.media.plugin.IPluginCallback
import io.github.lakie.treadmill.media.plugin.IPluginHost
import io.github.lakie.treadmill.media.plugin.PluginContract
import io.github.lakie.treadmill.mediaplugins.CallbackRate
import io.github.lakie.treadmill.mediaplugins.InstalledPlugin
import io.github.lakie.treadmill.mediaplugins.PluginArchive
import io.github.lakie.treadmill.mediaplugins.PluginException
import io.github.lakie.treadmill.mediaplugins.PluginFormat
import io.github.lakie.treadmill.mediaplugins.PluginSessionState
import io.github.lakie.treadmill.mediaplugins.PluginStore
import io.github.lakie.treadmill.mediaplugins.StringStore
import io.github.lakie.treadmill.mediaplugins.VerifiedPlugin
import io.github.lakie.treadmill.usbmedia.MediaKind
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Файлові плагіни програвання в головному процесі (docs/dev/media-plugins.md): встановлення,
 * облік, права на файли, запуск у **ізольованому** процесі [PluginHostService]. Сам код плагіна
 * тут ніколи не завантажується — лише перевіряються хеші й передаються шлях і дескриптор файлу.
 */
object MediaPlugins {
    private var app: Context? = null
    private lateinit var store: PluginStore
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    val deviceAbis: List<String> get() = Build.SUPPORTED_ABIS.toList()

    fun init(context: Context) {
        if (app != null) return
        val c = context.applicationContext
        app = c
        val prefs = c.getSharedPreferences("media_plugins", Context.MODE_PRIVATE)
        store = PluginStore(root(c), object : StringStore {
            override fun get(key: String): String? = prefs.getString(key, null)
            override fun put(key: String, value: String?) {
                prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
            }
            override fun keys(): Set<String> = prefs.all.keys
        })
        // Недовстановлені перевірки з минулого запуску.
        io.execute { verifyRoot(c).deleteRecursively() }
    }

    private fun root(c: Context) = File(c.filesDir, "plugins")

    /** Тимчасові каталоги перевірки архівів (розпакування з межами, docs/dev/media-plugins.md). */
    private fun verifyRoot(c: Context) = File(c.cacheDir, "plugin-verify")

    /** Перевірити архів; відхилений одразу прибирається з кешу. Лише фоновий потік. */
    private fun verifyAndCheck(c: Context, file: File): PluginStore.InstallCheck {
        val v = PluginArchive.verify(file, verifyRoot(c))
        val check = try {
            store.check(v, deviceAbis)
        } catch (t: Throwable) {
            v.discard()
            throw t
        }
        if (check is PluginStore.InstallCheck.Rejected) v.discard()
        return check
    }

    /** Людина скасувала встановлення — прибрати перевірені файли. */
    fun discard(p: VerifiedPlugin) {
        io.execute { p.discard() }
    }

    fun list(): List<InstalledPlugin> = if (app == null) emptyList() else store.list()

    fun engines(): List<PlaybackEngine> = list().filter { it.enabled }.map { PluginEngine(it) }

    fun priority(ext: String): String? = if (app == null) null else store.priority(ext)

    fun setPriority(ext: String, id: String?) = store.setPriority(ext, id)

    fun priorities(): Map<String, String> = if (app == null) emptyMap() else store.priorities()

    fun setEnabled(id: String, on: Boolean) = store.setEnabled(id, on)

    fun uninstall(id: String, forgetKey: Boolean) {
        store.uninstall(id, forgetKey)
        Diag.log("plugin", "видалено $id")
    }

    // ---- встановлення ----

    /** Перевірити архів у фоні. [done] — у головному потоці: перевірка + що буде, або помилка. */
    fun inspect(file: File, done: (Result<PluginStore.InstallCheck>) -> Unit) {
        val c = app ?: return
        io.execute {
            val r = runCatching { verifyAndCheck(c, file) }
            main.post { done(r) }
        }
    }

    /** Завантажити з https (лише за дією людини) у кеш і перевірити. */
    fun download(url: String, done: (Result<Pair<File, PluginStore.InstallCheck>>) -> Unit) {
        val c = app ?: return
        io.execute {
            val r = runCatching {
                val u = Uri.parse(url.trim())
                if (u.scheme != "https" || u.host.isNullOrEmpty()) throw PluginException("Лише посилання https://")
                val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
                val target = File(c.cacheDir, "plugin-download.${PluginFormat.ARCHIVE_EXTENSION}")
                client.newCall(Request.Builder().url(url.trim()).build()).execute().use { resp ->
                    // Переадресація GitHub веде на інший https-хост — OkHttp не пускає https → http.
                    if (!resp.isSuccessful) throw PluginException("Сервер відповів ${resp.code}")
                    if (resp.request.url.scheme != "https") throw PluginException("Переадресація не на https")
                    val body = resp.body ?: throw PluginException("Порожня відповідь")
                    if (body.contentLength() > PluginFormat.MAX_TOTAL_BYTES) throw PluginException("Файл завеликий")
                    target.outputStream().use { out ->
                        val src = body.byteStream()
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = src.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > PluginFormat.MAX_TOTAL_BYTES) throw PluginException("Файл завеликий")
                            out.write(buf, 0, n)
                        }
                    }
                }
                try {
                    target to verifyAndCheck(c, target)
                } finally {
                    target.delete()
                }
            }
            main.post { done(r) }
        }
    }

    /** Встановити після підтвердження людини (TOFU-відбиток запам'ятовується). */
    fun install(p: VerifiedPlugin, done: (Result<InstalledPlugin>) -> Unit) {
        val c = app ?: return
        io.execute {
            val r = runCatching {
                store.install(p, deviceAbis).also {
                    fixPermissions(c, it)
                    Diag.log("plugin", "встановлено ${it.id} ${it.manifest.version}")
                    // Старі класи цього плагіна вже в ізольованому процесі — перезапустити його.
                    PluginHost.restartIfLoaded(c, it.id)
                }
            }
            if (r.isFailure) p.discard()
            main.post { done(r) }
        }
    }

    /** Архіви `.tplug` на флешках і в Download (без рекурсії глибше двох рівнів). */
    fun findArchives(done: (List<File>) -> Unit) {
        io.execute {
            @Suppress("DEPRECATION")
            val roots = UsbVolumes.readable.map { File(it.path) } + Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val found = ArrayList<File>()
            fun scan(d: File, depth: Int) {
                d.listFiles()?.forEach { f ->
                    if (found.size >= 50) return
                    if (f.isFile && f.name.endsWith(".${PluginFormat.ARCHIVE_EXTENSION}")) found += f
                    else if (f.isDirectory && depth > 0 && !f.name.startsWith(".")) scan(f, depth - 1)
                }
            }
            roots.forEach { scan(it, 2) }
            main.post { done(found.sortedBy { it.name.lowercase() }) }
        }
    }

    /**
     * Права для ізольованого процесу: каталоги — лише прохід (`--x` для інших, без переліку),
     * файли плагіна — читання (`r--`). Власник — наш uid, запис — лише нам. Решта наших файлів
     * лишається 0600 і ізольованому процесу недоступна.
     */
    private fun fixPermissions(c: Context, p: InstalledPlugin) {
        listOf(c.filesDir, root(c)).forEach { d ->
            d.setExecutable(true, false)
            d.setReadable(false, false)
            d.setReadable(true, true)
        }
        p.dir.walkTopDown().forEach { f ->
            if (f.isDirectory) {
                f.setReadable(false, false)
                f.setReadable(true, true)
                f.setExecutable(true, false)
            } else {
                f.setReadable(true, false)
                f.setWritable(false, false)
                f.setWritable(true, true)
                f.setExecutable(f.name.endsWith(".so"), false)
            }
        }
    }

    // ---- запуск ----

    internal fun failure(p: InstalledPlugin): String? = if (store.recordFailure(p.id)) {
        Diag.log("plugin", "${p.id} вимкнено після ${PluginStore.MAX_FAILURES} збоїв")
        "Плагін «${p.manifest.name}» вимкнено після ${PluginStore.MAX_FAILURES} збоїв поспіль (Налаштування › Плагіни)."
    } else {
        null
    }

    internal fun success(p: InstalledPlugin) = store.recordSuccess(p.id)

    internal fun verify(p: InstalledPlugin): String? = store.verifyFiles(p)

    internal fun abiDir(p: InstalledPlugin): String? {
        val abi = p.manifest.abiFor(deviceAbis) ?: return null
        if (abi.isEmpty()) return null
        return File(p.dir, "lib/$abi").takeIf { it.isDirectory }?.path
    }
}

/** Рушій-плагін: та сама поведінка для UI, що й вбудований ([PlaybackEngine]). */
class PluginEngine(private val plugin: InstalledPlugin) : PlaybackEngine {
    override val id: String = "plugin:" + plugin.id
    override val name: String = plugin.manifest.name
    val pluginId: String get() = plugin.id

    override fun kindOf(fileName: String): MediaKind? = plugin.manifest.kindOf(fileName)

    override fun open(context: Context, source: String, title: String, surface: Surface?, listener: (PlayerState) -> Unit): PlaybackSession =
        PluginSessionImpl(context.applicationContext, plugin, source, title, surface, listener)

    override fun equals(other: Any?): Boolean = other is PluginEngine && other.id == id
    override fun hashCode(): Int = id.hashCode()
}

/**
 * З'єднання з ізольованим процесом. Один процес на всі плагіни; смерть процесу — помилка в усіх
 * його сеансах, консоль працює далі. Під'єднання й `load` — поза головним потоком із таймаутом.
 */
internal object PluginHost {
    private const val CONNECT_TIMEOUT_S = 5L
    private const val LOAD_TIMEOUT_S = 10L
    private val loader = Executors.newCachedThreadPool()

    @Volatile
    private var host: IPluginHost? = null
    private var connection: ServiceConnection? = null
    private val loaded = HashSet<String>()
    private val deathListeners = HashSet<(Boolean) -> Unit>()

    /** Блокує (не головний потік!) до під'єднання або таймауту. */
    fun connect(c: Context): IPluginHost? {
        host?.let { if (it.asBinder().isBinderAlive) return it }
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val h = IPluginHost.Stub.asInterface(binder)
                try {
                    binder?.linkToDeath({ died(binder, expected = false) }, 0)
                } catch (_: RemoteException) {
                    // уже мертвий — onServiceDisconnected / наступна спроба
                }
                synchronized(this@PluginHost) { host = h }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) = died(null, expected = false)
        }
        synchronized(this) {
            connection?.let { runCatching { c.unbindService(it) } }
            connection = conn
        }
        if (!c.bindService(Intent(c, PluginHostService::class.java), conn, Context.BIND_AUTO_CREATE)) return null
        latch.await(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        return host
    }

    /** load() з таймаутом. @return null — готово, інакше причина. */
    fun load(h: IPluginHost, p: InstalledPlugin, dexPath: String, nativeDir: String?): String? {
        synchronized(this) { if (p.id in loaded) return null }
        val f = loader.submit<String?> { h.load(p.id, dexPath, nativeDir, p.manifest.entry, p.manifest.contract) }
        return try {
            f.get(LOAD_TIMEOUT_S, TimeUnit.SECONDS).also { if (it == null) synchronized(this) { loaded += p.id } }
        } catch (e: java.util.concurrent.TimeoutException) {
            f.cancel(true)
            "не завантажився за $LOAD_TIMEOUT_S с"
        } catch (e: java.util.concurrent.ExecutionException) {
            "процес плагінів недоступний (${e.cause?.javaClass?.simpleName})"
        }
    }

    fun addDeathListener(l: (Boolean) -> Unit) = synchronized(this) { deathListeners += l }
    fun removeDeathListener(l: (Boolean) -> Unit) = synchronized(this) { deathListeners -= l }

    /**
     * Після оновлення плагіна, вже завантаженого в ізольований процес: від'єднатися — сервіс
     * завершує свій процес в onDestroy, наступний сеанс підніме новий і завантажить нові файли.
     * Відкриті сеанси отримують «expected»-смерть: це не збій плагіна, лічильник не росте.
     */
    fun restartIfLoaded(c: Context, pluginId: String) {
        val conn = synchronized(this) {
            if (pluginId !in loaded) return
            retired = host?.asBinder()
            connection.also { connection = null }
        }
        died(null, expected = true)
        conn?.let { main.post { runCatching { c.unbindService(it) } } }
    }

    private val main = Handler(Looper.getMainLooper())
    private var retired: IBinder? = null

    private fun died(binder: IBinder?, expected: Boolean) {
        val ls = synchronized(this) {
            // Запізніла смерть старого процесу після перезапуску не чіпає нове з'єднання.
            val h = host
            if (binder != null && h != null && h.asBinder() !== binder) return
            if (binder != null && binder === retired) return
            host = null
            loaded.clear()
            deathListeners.toList()
        }
        Diag.log("plugin", if (expected) "процес плагінів перезапускається після оновлення" else "ізольований процес плагінів завершився")
        ls.forEach { it(expected) }
    }
}

private class PluginSessionImpl(
    private val c: Context,
    private val plugin: InstalledPlugin,
    private val source: String,
    title: String,
    private var surface: Surface?,
    private val listener: (PlayerState) -> Unit,
) : PlaybackSession {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val session = NEXT.incrementAndGet()
    private val watch = PluginSessionState(plugin.manifest.name, { android.os.SystemClock.uptimeMillis() })
    private var host: IPluginHost? = null
    private var released = false
    private var playWhenReady = false
    private var pendingSeek = -1L
    private var volume = 1f
    private var counted = false
    private val onDeath: (Boolean) -> Unit = { expected ->
        main.post {
            if (released) return@post
            host = null
            if (expected) {
                // Оновлення плагіна — не збій.
                watch.onError("плагін оновлено, відкрийте файл ще раз")
                report()
            } else {
                fault { watch.died() }
            }
        }
    }

    /** Захист від зливи колбеків (ковзні вікна): прогрес/метадані ≤ 50/с, стани ≤ 10/с зі злиттям. */
    private val rate = CallbackRate(clock = { android.os.SystemClock.uptimeMillis() })
    private val drainScheduled = java.util.concurrent.atomic.AtomicBoolean()

    private val ticker = object : Runnable {
        override fun run() {
            if (released) return
            if (watch.check()) report()
            if (!watch.isFinished) main.postDelayed(this, 1_000)
        }
    }

    // Колбеки приходять на binder-потоці від чужого коду: лише прості типи (без Bundle), рядки
    // обрізаються, частота обмежена (стан і помилка — поза загальною межею), усе під try/catch(Throwable) ще до main.post.
    private val callback = object : IPluginCallback.Stub() {
        override fun onState(s: Int, state: Int) = guarded(s, {
            rate.allowState(state).also { ok -> if (!ok) scheduleDrain() }
        }) { applyState(state) }

        override fun onProgress(s: Int, positionMs: Long, durationMs: Long) = guarded(s, { rate.allow(android.os.SystemClock.uptimeMillis(), progress = true) }) {
            watch.onProgress(positionMs, durationMs)
            report()
        }

        override fun onError(s: Int, code: Int, message: String?) {
            val text = clip(message)
            guarded(s, { rate.allowError() }) {
                watch.onError(text)
                report()
            }
        }

        override fun onMetadata(s: Int, title: String?, artist: String?, videoWidth: Int, videoHeight: Int) {
            val t = clip(title)
            guarded(s, { rate.allow(android.os.SystemClock.uptimeMillis(), progress = false) }) {
                watch.onMetadata(t)
                report()
            }
        }
    }

    private fun applyState(state: Int) {
        watch.onState(state)
        if (state == PluginContract.STATE_READY) {
            if (pendingSeek >= 0) call { it.seekTo(session, pendingSeek) }
            if (playWhenReady) play()
        }
        report()
    }

    /** Відкладений (злитий) останній стан — щойно межа частоти дозволить. */
    private val drainPending: Runnable = object : Runnable {
        override fun run() {
            drainScheduled.set(false)
            if (released) return
            val st = rate.takePending()
            if (st != null) applyState(st) else scheduleDrain()
        }
    }

    /** Один відкладений запуск на раз, хоч би скільки станів відкинула межа. */
    private fun scheduleDrain() {
        if (rate.hasPending && drainScheduled.compareAndSet(false, true)) main.postDelayed(drainPending, 200)
    }

    private fun clip(text: String?): String? = text?.take(PluginContract.MAX_TEXT)?.filter { it >= ' ' || it == '\n' }

    private fun guarded(s: Int, allowed: () -> Boolean, block: () -> Unit) {
        try {
            if (s != session || !allowed()) return
            post(s) {
                try {
                    block()
                } catch (t: Throwable) {
                    Diag.log("plugin", "колбек плагіна: ${t.javaClass.simpleName}")
                }
            }
        } catch (_: Throwable) {
            // нічого з колбека плагіна не може покласти консоль
        }
    }

    override val state: PlayerState get() = watch.state

    init {
        watch.opened(title)
        PluginHost.addDeathListener(onDeath)
        main.postDelayed(ticker, 1_000)
        io.execute { start(title) }
    }

    private fun start(title: String) {
        // 1. Хеші файлів — перед кожним завантаженням.
        val bad = MediaPlugins.verify(plugin)
        if (bad != null) {
            main.post { fault { watch.failed("Плагін «${plugin.manifest.name}» не завантажено: $bad.") } }
            return
        }
        // 2. Ізольований процес і load() з таймаутами.
        val h = PluginHost.connect(c)
        if (h == null) {
            main.post { fault { watch.failed("Плагін «${plugin.manifest.name}»: ізольований процес не запустився.") } }
            return
        }
        val err = PluginHost.load(h, plugin, java.io.File(plugin.dir, plugin.manifest.dex).path, MediaPlugins.abiDir(plugin))
        if (err != null) {
            main.post { fault { watch.failed("Плагін «${plugin.manifest.name}» несумісний із цим планшетом: $err") } }
            return
        }
        // 3. Дескриптор лише цього файлу, лише читання.
        val fd = try {
            if (source.startsWith("content://")) c.contentResolver.openFileDescriptor(Uri.parse(source), "r")
            else ParcelFileDescriptor.open(java.io.File(source), ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
        if (fd == null) {
            main.post {
                watch.onError("не вдалося відкрити файл. Флешку вийняли?")
                report()
            }
            return
        }
        main.post {
            if (released) {
                runCatching { fd.close() }
                return@post
            }
            host = h
            val opts = Bundle().apply { putString(PluginContract.OPTION_TITLE, title) }
            try {
                h.open(session, plugin.id, fd, null, surface, opts, callback)
            } catch (e: RemoteException) {
                fault { watch.died() }
            } finally {
                // Дескриптор уже передано (дубльовано binder'ом) — свій примірник закриваємо.
                runCatching { fd.close() }
            }
            call { it.setVolume(session, volume) }
        }
    }

    override fun play() {
        if (watch.state.status == PlayerStatus.PREPARING || host == null) {
            playWhenReady = true
            return
        }
        watch.commandSent()
        rate.commandSent()
        call { it.play(session) }
    }

    override fun pausePlayback() {
        playWhenReady = false
        if (host == null) return
        watch.commandSent()
        rate.commandSent()
        call { it.pause(session) }
    }

    override fun seekTo(positionMs: Long) {
        if (host == null || watch.state.status == PlayerStatus.PREPARING) {
            pendingSeek = positionMs
            return
        }
        call { it.seekTo(session, positionMs) }
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        call { it.setVolume(session, volume) }
    }

    override fun setSurface(surface: Surface?) {
        this.surface = surface
        call { it.setSurface(session, surface) }
    }

    /**
     * Виклик oneway: чи плагін уміє ([io.github.lakie.treadmill.media.plugin.PlaybackRateControl]),
     * тут не відомо — true означає «надіслано», перевірку робить `RateProbe` за позицією.
     */
    override fun setRate(rate: Float): Boolean {
        if (host == null || rate.isNaN()) return false
        call { it.setRate(session, rate) }
        return true
    }

    override fun release() {
        if (released) return
        released = true
        main.removeCallbacks(ticker)
        main.removeCallbacks(drainPending)
        PluginHost.removeDeathListener(onDeath)
        call { it.close(session) }
        host = null
        io.shutdown()
        if (watch.reachedPlaying && !counted) {
            counted = true
            MediaPlugins.success(plugin)
        }
    }

    private fun call(action: (IPluginHost) -> Unit) {
        val h = host ?: return
        try {
            action(h) // усі методи oneway — не блокують
        } catch (_: RemoteException) {
            fault { watch.died() }
        }
    }

    private fun post(s: Int, block: () -> Unit) {
        if (s != session) return
        main.post { if (!released) block() }
    }

    private fun fault(block: () -> Unit) {
        block()
        report()
    }

    /**
     * Кінець сеансу рахується один раз: збій плагіна (смерть, зависання, не завантажився) — до
     * вимкнення після 3 поспіль; сеанс, що дійшов до відтворення, скидає лічильник.
     */
    private fun report() {
        if (watch.isFinished && !counted) {
            counted = true
            if (watch.pluginFault) {
                val extra = MediaPlugins.failure(plugin)
                listener(if (extra == null) watch.state else watch.state.copy(error = watch.state.error + "\n" + extra))
                return
            }
            if (watch.reachedPlaying) MediaPlugins.success(plugin)
        }
        listener(watch.state)
    }

    private companion object {
        val NEXT = AtomicInteger()
    }
}
