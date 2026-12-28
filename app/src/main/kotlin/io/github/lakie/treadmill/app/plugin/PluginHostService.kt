package io.github.lakie.treadmill.app.plugin

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import android.view.Surface
import dalvik.system.DexClassLoader
import io.github.lakie.treadmill.media.plugin.IPluginCallback
import io.github.lakie.treadmill.media.plugin.IPluginHost
import io.github.lakie.treadmill.media.plugin.PlaybackEngine
import io.github.lakie.treadmill.media.plugin.PlaybackListener
import io.github.lakie.treadmill.media.plugin.PlaybackRateControl
import io.github.lakie.treadmill.media.plugin.PlaybackSession
import io.github.lakie.treadmill.media.plugin.PluginContract
import java.io.File

/**
 * Ізольований процес плагінів (docs/dev/media-plugins.md). Оголошено в маніфесті з
 * `android:isolatedProcess="true"`, `android:process=":plugin"`: окремий uid без наших дозволів —
 * не може прив'язатися до ITreadmill, не має signature-дозволів, не читає наших даних, без мережі.
 *
 * **Єдине місце, де завантажується сторонній код** (`DexClassLoader`; `.so` вантажить сам плагін
 * з наданого каталогу). Сторож у `:media-plugins` перевіряє, що ніде більше в `app/` цього немає.
 * Не вийшло завантажити — плагін «несумісний», без жодного запасного неізольованого режиму.
 */
class PluginHostService : Service() {
    private val engines = HashMap<String, PlaybackEngine>()
    private val sessions = HashMap<Int, PlaybackSession>()

    private val binder = object : IPluginHost.Stub() {
        override fun load(pluginId: String, dexPath: String, nativeLibDir: String?, entryClass: String, contractVersion: Int): String? {
            if (!callerIsConsole()) return "відмовлено"
            synchronized(engines) {
                if (engines.containsKey(pluginId)) return null
                if (contractVersion != PluginContract.CONTRACT_VERSION) return "несумісний: контракт $contractVersion"
                // Запобіжник: ізольований процес має власний uid (99000–99999), не uid застосунку.
                if (Process.myUid() == applicationInfo.uid) return "несумісний: процес не ізольований"
                return try {
                    val dex = File(dexPath)
                    if (!dex.canRead()) return "несумісний: ізольований процес не може прочитати код плагіна"
                    // API 23: optimizedDirectory = null означає /data/dalvik-cache, куди писати не можна.
                    // Пробуємо власний codeCacheDir; ізольованому uid він зазвичай недоступний — тоді
                    // null і ART виконує dex без оптимізації (повільніше). Ризик описано в media-plugins.md.
                    val loader = DexClassLoader(dexPath, optimizedDir(), nativeLibDir, PluginHostService::class.java.classLoader)
                    val cls = loader.loadClass(entryClass)
                    val engine = cls.getDeclaredConstructor().newInstance() as? PlaybackEngine
                        ?: return "несумісний: $entryClass не реалізує PlaybackEngine"
                    engine.init(applicationContext, nativeLibDir)
                    engines[pluginId] = engine
                    null
                } catch (e: Throwable) {
                    // Throwable: UnsatisfiedLinkError, VerifyError тощо — теж «несумісний», процес живе.
                    Log.w(TAG, "плагін $pluginId: ${e.javaClass.simpleName}")
                    "несумісний: ${e.javaClass.simpleName}: ${e.message?.take(160).orEmpty()}"
                }
            }
        }

        override fun open(session: Int, pluginId: String, media: ParcelFileDescriptor?, mimeType: String?, surface: Surface?, options: Bundle?, callback: IPluginCallback?) {
            if (!callerIsConsole() || callback == null || media == null) {
                runCatching { media?.close() }
                return
            }
            val engine = synchronized(engines) { engines[pluginId] }
            if (engine == null) {
                runCatching { media.close() }
                runCatching { callback.onError(session, PluginContract.ERROR_INTERNAL, "плагін не завантажено") }
                return
            }
            val listener = object : PlaybackListener {
                override fun onState(state: Int) = safe { callback.onState(session, state) }
                override fun onProgress(positionMs: Long, durationMs: Long) = safe { callback.onProgress(session, positionMs, durationMs) }
                override fun onError(code: Int, message: String?) = safe { callback.onError(session, code, message?.take(PluginContract.MAX_TEXT)) }
                override fun onMetadata(title: String?, artist: String?, videoWidth: Int, videoHeight: Int) = safe {
                    callback.onMetadata(session, title?.take(PluginContract.MAX_TEXT), artist?.take(PluginContract.MAX_TEXT), videoWidth, videoHeight)
                }
            }
            try {
                val s = engine.open(media, mimeType, surface, options ?: Bundle(), listener)
                synchronized(sessions) { sessions[session] = s }
            } catch (e: Throwable) {
                runCatching { media.close() }
                listener.onError(PluginContract.ERROR_INTERNAL, "${e.javaClass.simpleName}: ${e.message?.take(160).orEmpty()}")
            }
        }

        override fun setSurface(session: Int, surface: Surface?) = on(session) { it.setSurface(surface) }
        override fun play(session: Int) = on(session) { it.play() }
        override fun pause(session: Int) = on(session) { it.pause() }
        override fun seekTo(session: Int, positionMs: Long) = on(session) { it.seekTo(positionMs) }
        override fun setVolume(session: Int, volume: Float) = on(session) { it.setVolume(volume) }

        // Необов'язкове розширення контракту 1: сеанс без PlaybackRateControl швидкість ігнорує.
        override fun setRate(session: Int, rate: Float) = on(session) {
            if (!rate.isNaN()) (it as? PlaybackRateControl)?.setRate(rate.coerceIn(MIN_RATE, MAX_RATE))
        }

        override fun close(session: Int) {
            if (!callerIsConsole()) return
            val s = synchronized(sessions) { sessions.remove(session) } ?: return
            runCatching { s.release() }
        }
    }

    private fun optimizedDir(): String? = try {
        codeCacheDir?.takeIf { it.isDirectory && it.canWrite() }?.path
    } catch (_: RuntimeException) {
        null
    }

    /** Лише наш застосунок (його uid). Ізольований сервіс і так не експортовано. */
    private fun callerIsConsole(): Boolean = Binder.getCallingUid() == applicationInfo.uid

    private fun on(session: Int, action: (PlaybackSession) -> Unit) {
        if (!callerIsConsole()) return
        val s = synchronized(sessions) { sessions[session] } ?: return
        try {
            action(s)
        } catch (e: RuntimeException) {
            Log.w(TAG, "сеанс $session: ${e.javaClass.simpleName}")
        }
    }

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (_: RemoteException) {
            // консоль пішла — сеанс закриють разом із процесом
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        synchronized(sessions) {
            sessions.values.forEach { runCatching { it.release() } }
            sessions.clear()
        }
        super.onDestroy()
        // Завантажені класи живуть, доки живе процес. Після від'єднання (оновлення плагіна,
        // консоль закрила всі сеанси) процес завершується, щоб наступний load() узяв нові файли.
        if (Process.myUid() != applicationInfo.uid) Process.killProcess(Process.myPid())
    }

    private companion object {
        const val TAG = "PluginHost"
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 2.0f
    }
}
