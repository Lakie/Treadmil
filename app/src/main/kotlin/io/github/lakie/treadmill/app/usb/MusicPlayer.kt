package io.github.lakie.treadmill.app.usb

import android.content.Context
import android.media.AudioManager
import io.github.lakie.treadmill.app.voice.AudioDuck
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.usbmedia.MediaNode
import io.github.lakie.treadmill.usbmedia.PlayQueue
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import io.github.lakie.treadmill.usbmedia.Removal
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Музика з флешки у фоні: живе в процесі консолі, тож грає далі, коли людина перемикає вкладки.
 * Черга, перемішування, ⏮ ⏯ ⏭, гучність (системна гучність музики). Флешку вийняли — плеєр
 * зупиняється без падіння, і більше нічого. Усі методи — з головного потоку.
 */
object MusicPlayer {
    private var app: Context? = null
    private var queue: PlayQueue? = null
    private var session: PlaybackSession? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    var state: PlayerState = PlayerState()
        private set

    /** Повідомлення людині (помилка відтворення, носій вийнято); null — немає. */
    var message: String? = null
        private set

    val isActive: Boolean get() = queue != null && state.status != PlayerStatus.IDLE
    val isPlaying: Boolean get() = state.status == PlayerStatus.PLAYING || state.status == PlayerStatus.PREPARING
    val shuffled: Boolean get() = queue?.shuffled == true
    val current: MediaNode? get() = queue?.current
    fun upcoming(): List<MediaNode> = queue?.upcoming().orEmpty()
    val position: Int get() = queue?.position ?: -1

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        UsbVolumes.addRemovalListener { path -> onVolumeGone(path) }
        // Фраза голосового тренера — музику приглушуємо (docs/dev/voice-coach.md).
        AudioDuck.addListener { session?.setVolume(AudioDuck.volume) }
    }

    fun addListener(l: () -> Unit) {
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
    }

    /** «Відтворити теку» або дотик на трек: черга — аудіо цієї теки, з вибраного треку. */
    fun playAll(context: Context, tracks: List<MediaNode>, start: Int = 0) {
        init(context)
        if (tracks.isEmpty()) return
        val shuffle = queue?.shuffled == true
        queue = PlayQueue(tracks, start).also { it.setShuffle(shuffle) }
        Diag.log("media", "музика: ${tracks.size} треків")
        openCurrent()
    }

    fun toggle() {
        val s = session
        when {
            s == null || state.status == PlayerStatus.ERROR || state.status == PlayerStatus.COMPLETED -> openCurrent()
            state.status == PlayerStatus.PLAYING -> s.pausePlayback()
            else -> s.play()
        }
    }

    /** Пауза ззовні (почалося відео). */
    fun pausePlayback() {
        session?.pausePlayback()
    }

    fun next() {
        val q = queue ?: return
        if (q.next() != null) openCurrent()
    }

    fun previous() {
        val q = queue ?: return
        // Як у плеєрах: далі ніж 3 с від початку — на початок треку.
        if (state.positionMs > 3_000 && session != null && state.status != PlayerStatus.ERROR) {
            session?.seekTo(0)
            return
        }
        q.previous()
        openCurrent()
    }

    fun jumpTo(playPosition: Int) {
        val q = queue ?: return
        q.jumpTo(playPosition)
        openCurrent()
    }

    fun setShuffle(on: Boolean) {
        queue?.setShuffle(on)
        changed()
    }

    /** Гучність: системний потік музики (динаміки консолі або Bluetooth, як маршрутизує Android). */
    fun volumeStep(context: Context, up: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
    }

    /** Прибрати чергу й звільнити плеєр. */
    fun close() {
        session?.release()
        session = null
        queue = null
        state = PlayerState()
        message = null
        changed()
    }

    private fun openCurrent(engineOverride: PlaybackEngine? = null) {
        val ctx = app ?: return
        val track = queue?.current ?: return close()
        session?.release()
        message = null
        val engine = engineOverride ?: PlaybackEngines.forFile(track.name) ?: PlaybackEngines.builtin
        var self: PlaybackSession? = null
        self = engine.open(ctx, track.id, track.name, null) { s ->
            if (session !== self) return@open // колбек старого сеансу
            state = s
            when (s.status) {
                PlayerStatus.COMPLETED -> if (queue?.hasNext() == true) next() else changed()
                PlayerStatus.ERROR -> {
                    session?.release()
                    session = null
                    // Рушій не впорався — один раз спробувати інший (вбудований → плагін, що оголосив формат).
                    val fallback = if (engineOverride == null) PlaybackEngines.fallbackFor(track.name, engine) else null
                    if (fallback != null) {
                        Diag.log("media", "музика: інший рушій ${fallback.id}")
                        openCurrent(fallback)
                    } else {
                        message = s.error
                        changed()
                    }
                }
                else -> changed()
            }
        }
        session = self
        state = self.state
        if (AudioDuck.ducked) self.setVolume(AudioDuck.volume)
        self.play()
        changed()
    }

    private fun onVolumeGone(path: String?) {
        val q = queue ?: return
        val playing = q.current?.id
        val currentGone = q.removeIf { Removal.affects(it.id, path) }
        if (currentGone || Removal.affects(playing, path)) {
            session?.release()
            session = null
            state = PlayerState(PlayerStatus.IDLE, title = state.title)
            message = "Флешку вийнято — музику зупинено."
            Diag.log("media", "носій зник, музику зупинено")
        }
        if (q.size == 0) {
            queue = null
            state = PlayerState()
        }
        changed()
    }

    private fun changed() {
        listeners.forEach { it() }
    }
}
