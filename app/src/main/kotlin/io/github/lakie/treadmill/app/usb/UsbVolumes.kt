package io.github.lakie.treadmill.app.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaCodecList
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import android.util.Log
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.usbmedia.Volume
import io.github.lakie.treadmill.usbmedia.Volumes
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Змонтовані носії (docs/dev/usb-media.md): `StorageManager` (прихований `getVolumeList` на
 * Android 6 — через рефлексію, з запасом), `getExternalFilesDirs`, `/proc/mounts`, відомі шляхи
 * Rockchip. Перелік оновлюється у фоні при старті й на ACTION_MEDIA_MOUNTED / UNMOUNTED /
 * REMOVED / BAD_REMOVAL / EJECT. Головний потік не сканує нічого.
 */
object UsbVolumes {
    private const val TAG = "UsbVolumes"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val removalListeners = CopyOnWriteArrayList<(String?) -> Unit>()
    private var started = false

    @Volatile
    var volumes: List<Volume> = emptyList()
        private set

    /** Носій, з якого можна читати (для плитки «Флешка»). */
    val readable: List<Volume> get() = volumes.filter { it.readable }

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (started) return
            started = true
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val path = intent.data?.path
                Diag.log("usb", "${intent.action?.substringAfterLast('.')} ${path.orEmpty()}")
                if (intent.action != Intent.ACTION_MEDIA_MOUNTED) removalListeners.forEach { it(path) }
                refresh(app)
            }
        }, filter)
        refresh(app)
    }

    fun addListener(l: () -> Unit) {
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
    }

    /** Носій зник: шлях з інтенту (може бути null). */
    fun addRemovalListener(l: (String?) -> Unit) {
        removalListeners += l
    }

    fun removeRemovalListener(l: (String?) -> Unit) {
        removalListeners -= l
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        io.execute {
            val found = try {
                scan(app)
            } catch (e: Exception) {
                Log.w(TAG, "пошук носіїв: ${e.javaClass.simpleName}")
                emptyList()
            }
            if (found != volumes) Diag.log("usb", "носії: ${Volumes.describe(found)}")
            volumes = found
            // MediaCodecList — повільний системний виклик: лише тут, у фоні, один раз.
            if (decoderInfo == null) decoderInfo = decoders()
            main.post { listeners.forEach { it() } }
        }
    }

    private fun scan(context: Context): List<Volume> {
        val cands = ArrayList<Pair<String, String>>()
        cands += storageManagerVolumes(context).map { it to Volumes.SOURCE_STORAGE_MANAGER }
        context.getExternalFilesDirs(null).filterNotNull().forEach { d ->
            Volumes.rootOfAppDir(d.path)?.let { cands += it to Volumes.SOURCE_APP_DIRS }
        }
        val mounts = try {
            File("/proc/mounts").readText()
        } catch (_: Exception) {
            ""
        }
        cands += Volumes.fromProcMounts(mounts).map { it to Volumes.SOURCE_PROC_MOUNTS }
        cands += Volumes.knownCandidates { root -> File(root).list()?.toList() }
        // Вбудована пам'ять — не флешка.
        val primary = Environment.getExternalStorageDirectory()?.let { runCatching { it.canonicalPath }.getOrNull() }
        return Volumes.merge(cands.filter { (p, _) -> runCatching { File(p).canonicalPath }.getOrNull() != primary })
    }

    /** `StorageManager.getVolumeList()` (прихований API 23) — лише знімні й змонтовані. */
    private fun storageManagerVolumes(context: Context): List<String> = try {
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val list = sm.javaClass.getMethod("getVolumeList").invoke(sm) as Array<*>
        list.filterNotNull().mapNotNull { v ->
            val c = v.javaClass
            val removable = runCatching { c.getMethod("isRemovable").invoke(v) as Boolean }.getOrDefault(true)
            val state = runCatching { c.getMethod("getState").invoke(v) as String }.getOrDefault(Environment.MEDIA_MOUNTED)
            val path = runCatching { c.getMethod("getPath").invoke(v) as String }.getOrNull()
            path.takeIf { removable && (state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY) }
        }
    } catch (_: Exception) {
        emptyList()
    }

    @Volatile
    private var decoderInfo: String? = null

    /**
     * Рядок «Носії: …» для діагностики, з апаратним декодуванням відео. Без звертань до диска
     * чи системних служб — можна з головного потоку; дані оновлює [refresh] у фоні.
     */
    fun diagnostics(): String {
        val v = Volumes.describe(volumes)
        return "Носії: $v\nДекодери відео: ${decoderInfo ?: "перевіряємо…"}"
    }

    private fun decoders(): String = try {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        listOf("video/avc" to "H.264", "video/hevc" to "H.265", "video/x-vnd.on2.vp9" to "VP9").joinToString(", ") { (mime, name) ->
            val c = infos.filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
            val hw = c.any { !it.name.startsWith("OMX.google.") && !it.name.startsWith("c2.android.") }
            "$name " + when {
                hw -> "апаратний"
                c.isNotEmpty() -> "програмний"
                else -> "немає"
            }
        }
    } catch (_: Exception) {
        "невідомо"
    }
}
