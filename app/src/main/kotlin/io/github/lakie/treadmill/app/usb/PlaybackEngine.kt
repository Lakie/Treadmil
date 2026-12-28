package io.github.lakie.treadmill.app.usb

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.github.lakie.treadmill.app.plugin.MediaPlugins
import io.github.lakie.treadmill.app.plugin.PluginEngine
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.mediaplugins.EngineChoice
import io.github.lakie.treadmill.mediaplugins.EngineChooser
import io.github.lakie.treadmill.usbmedia.MediaFilter
import io.github.lakie.treadmill.usbmedia.MediaKind
import io.github.lakie.treadmill.usbmedia.PlaybackError
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import java.io.IOException

/**
 * Рушій програвання за інтерфейсом (docs/dev/usb-media.md): вбудований [BuiltinEngine] — одна
 * реалізація; інший рушій (наприклад, вбудований плагін) підключається ще однією, без змін у UI.
 * Рушій не має жодного доступу до доріжки: лише файл, Surface і звук.
 */
interface PlaybackEngine {
    val id: String
    val name: String

    /** Тип файлу, якщо рушій береться його грати (за назвою; кодек усередині покаже лише відкриття). */
    fun kindOf(fileName: String): MediaKind?

    /**
     * Відкрити файл ([source] — шлях або content-URI). [surface] — для відео, null — лише звук.
     * [listener] викликається в головному потоці.
     */
    fun open(context: Context, source: String, title: String, surface: Surface?, listener: (PlayerState) -> Unit): PlaybackSession
}

/** Один відкритий файл. Назви без `stop`: зупинка доріжки й плеєра — різні речі. */
interface PlaybackSession {
    val state: PlayerState
    fun play()
    fun pausePlayback()
    fun seekTo(positionMs: Long)
    fun setVolume(volume: Float)
    fun setSurface(surface: Surface?)

    /**
     * Швидкість відтворення 0,5–2,0 (віртуальні маршрути, docs/dev/virtual-routes.md). Не запускає
     * сеанс, що стоїть на паузі. false — рушій швидкість не міняє (тоді маршрут іде дискретно:
     * пауза й перемотування). true — команду прийнято; чи справді відео пішло швидше, перевіряє
     * `RateProbe` за позицією.
     */
    fun setRate(rate: Float): Boolean = false

    /** Звільнити все. Після цього сеанс мертвий, колбеків більше немає. */
    fun release()
}

/**
 * Доступні рушії: вбудований (за замовчуванням) і ввімкнені файлові плагіни (docs/dev/media-plugins.md,
 * код плагінів — лише в ізольованому процесі). Вибір — [EngineChooser]: пріоритет плагіна для
 * розширення з налаштувань, інакше вбудований, якщо знає формат, інакше плагін, що його оголосив.
 */
object PlaybackEngines {
    val builtin: PlaybackEngine = BuiltinEngine

    private fun plugins() = MediaPlugins.list()

    /** Рушій для файлу; null — формат ніхто не бере. */
    fun forFile(fileName: String): PlaybackEngine? = engineFor(
        EngineChooser.choose(fileName, plugins(), MediaPlugins.priority(PluginManifestExt.of(fileName))),
    )

    /** Що спробувати, коли [failed] не відтворив файл (вбудований → плагін; плагін → інший плагін). */
    fun fallbackFor(fileName: String, failed: PlaybackEngine): PlaybackEngine? {
        val exclude = (failed as? PluginEngine)?.let { setOf(it.pluginId) }.orEmpty()
        val choice = EngineChooser.choose(fileName, plugins(), null, builtinFailed = true, exclude = exclude)
        return (choice as? EngineChoice.Plugin)?.let { PluginEngine(it.plugin) }
    }

    fun kindOf(fileName: String): MediaKind? = EngineChooser.kindOf(fileName, plugins())

    private fun engineFor(c: EngineChoice): PlaybackEngine? = when (c) {
        EngineChoice.Builtin -> builtin
        is EngineChoice.Plugin -> PluginEngine(c.plugin)
        is EngineChoice.Unsupported -> null
    }
}

private object PluginManifestExt {
    fun of(name: String): String = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
}

/**
 * Вбудований рушій: Android `MediaPlayer` (Stagefright + апаратні декодери RK3368 через OMX).
 * Без сторонніх бібліотек, без GPL. Непідтримуваний кодек — [PlaybackError], а не падіння.
 */
object BuiltinEngine : PlaybackEngine {
    override val id: String = "builtin"
    override val name: String = "Вбудований плеєр Android"

    override fun kindOf(fileName: String): MediaKind? = MediaFilter.kindOf(fileName)

    override fun open(context: Context, source: String, title: String, surface: Surface?, listener: (PlayerState) -> Unit): PlaybackSession =
        BuiltinSession(context.applicationContext, source, title, surface, listener)
}

private class BuiltinSession(
    context: Context,
    source: String,
    private val title: String,
    surface: Surface?,
    private val listener: (PlayerState) -> Unit,
) : PlaybackSession {
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = MediaPlayer()
    private var prepared = false
    private var playWhenReady = false
    private var startAt = 0L

    override var state: PlayerState = PlayerState(PlayerStatus.PREPARING, title = title)
        private set

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (prepared) {
                emit(state.copy(positionMs = safe { p.currentPosition.toLong() } ?: state.positionMs, durationMs = safe { p.duration.toLong() }?.coerceAtLeast(0) ?: 0))
            }
            if (state.status == PlayerStatus.PLAYING) main.postDelayed(this, 500)
        }
    }

    init {
        val p = player!!
        @Suppress("DEPRECATION")
        p.setAudioStreamType(AudioManager.STREAM_MUSIC)
        p.setOnPreparedListener {
            prepared = true
            emit(state.copy(status = PlayerStatus.READY, durationMs = safe { it.duration.toLong() }?.coerceAtLeast(0) ?: 0))
            if (startAt > 0) safe { it.seekTo(startAt.toInt()) }
            if (playWhenReady) play()
        }
        p.setOnCompletionListener {
            main.removeCallbacks(ticker)
            emit(state.copy(status = PlayerStatus.COMPLETED, positionMs = state.durationMs))
        }
        p.setOnErrorListener { _, what, extra ->
            fail(PlaybackError.message(what, extra, title))
            true // true: без системного діалогу й без onCompletion
        }
        try {
            if (source.startsWith("content://")) p.setDataSource(context, Uri.parse(source)) else p.setDataSource(source)
            p.setSurface(surface)
            p.prepareAsync()
        } catch (e: IOException) {
            main.post { fail(PlaybackError.message(PlaybackError.MEDIA_ERROR_UNKNOWN, PlaybackError.MEDIA_ERROR_IO, title)) }
        } catch (e: RuntimeException) {
            // IllegalArgumentException / SecurityException / IllegalStateException — файл недоступний.
            main.post { fail("«$title»: не вдалося відкрити (${e.javaClass.simpleName}).") }
        }
    }

    override fun play() {
        val p = player ?: return
        if (!prepared) {
            playWhenReady = true
            return
        }
        if (safe { p.start() } != null) {
            emit(state.copy(status = PlayerStatus.PLAYING))
            if (rate != 1f) applyRate()
            main.removeCallbacks(ticker)
            main.post(ticker)
        }
    }

    override fun pausePlayback() {
        playWhenReady = false
        val p = player ?: return
        if (prepared && state.status == PlayerStatus.PLAYING) {
            safe { p.pause() }
            emit(state.copy(status = PlayerStatus.PAUSED, positionMs = safe { p.currentPosition.toLong() } ?: state.positionMs))
        }
    }

    override fun seekTo(positionMs: Long) {
        val p = player ?: return
        if (!prepared) {
            startAt = positionMs
            return
        }
        safe { p.seekTo(positionMs.coerceAtLeast(0).toInt()) }
        emit(state.copy(positionMs = positionMs))
    }

    override fun setVolume(volume: Float) {
        val v = volume.coerceIn(0f, 1f)
        safe { player?.setVolume(v, v) }
    }

    override fun setSurface(surface: Surface?) {
        safe { player?.setSurface(surface) }
    }

    /** Швидкість, яку ще не застосовано (на паузі `setPlaybackParams` запустив би відтворення). */
    private var rate = 1f

    override fun setRate(rate: Float): Boolean {
        if (rate.isNaN()) return false
        this.rate = rate.coerceIn(MIN_RATE, MAX_RATE)
        return applyRate()
    }

    /**
     * `MediaPlayer.setPlaybackParams` (API 23). Ненульова швидкість запускає відтворення, тому
     * лише під час PLAYING; на паузі запам'ятовуємо й застосовуємо в [play]. Декодер, що не вміє
     * (деякі OMX RK3368, аудіо без time-stretch), кидає IllegalArgument/IllegalState → false.
     */
    private fun applyRate(): Boolean {
        val p = player ?: return false
        if (!prepared || state.status != PlayerStatus.PLAYING) return true
        return safe { p.playbackParams = p.playbackParams.setSpeed(rate) } != null
    }

    override fun release() {
        main.removeCallbacks(ticker)
        val p = player ?: return
        player = null
        prepared = false
        safe { p.reset() }
        safe { p.release() }
    }

    private fun fail(message: String) {
        if (player == null) return
        Diag.log("media", "помилка: $message")
        main.removeCallbacks(ticker)
        emit(state.copy(status = PlayerStatus.ERROR, error = message))
        // Плеєр після помилки не придатний; звільняємо одразу (носій могли вийняти).
        val p = player
        player = null
        prepared = false
        safe { p?.reset() }
        safe { p?.release() }
    }

    private fun emit(s: PlayerState) {
        state = s
        listener(s)
    }

    private companion object {
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 2.0f
    }

    private inline fun <T> safe(block: () -> T): T? = try {
        block()
    } catch (_: IllegalStateException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
