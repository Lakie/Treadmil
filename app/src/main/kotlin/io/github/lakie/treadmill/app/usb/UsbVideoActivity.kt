package io.github.lakie.treadmill.app.usb

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import io.github.lakie.treadmill.app.panel.PanelService
import io.github.lakie.treadmill.app.ui.MATCH
import io.github.lakie.treadmill.app.ui.Palette
import io.github.lakie.treadmill.app.ui.WRAP
import io.github.lakie.treadmill.app.ui.button
import io.github.lakie.treadmill.app.ui.dp
import io.github.lakie.treadmill.app.ui.flp
import io.github.lakie.treadmill.app.ui.label
import io.github.lakie.treadmill.app.voice.AudioDuck
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import io.github.lakie.treadmill.usbmedia.Removal

/**
 * Відео з флешки на весь екран. Тонку панель доріжки поверх показує [PanelService], як для чужих
 * застосунків (консоль не на екрані). Дотик по відео — пауза/продовження; «‹» — назад у вікно.
 * Флешку вийняли — відео зупиняється з повідомленням.
 */
class UsbVideoActivity : Activity() {
    private var session: PlaybackSession? = null
    private var state = PlayerState()
    private lateinit var message: android.widget.TextView
    private var surfaceReady = false
    private var source = ""
    private val removal: (String?) -> Unit = { path -> if (Removal.affects(source, path)) gone() }

    /** Фраза голосового тренера — звук відео приглушуємо (docs/dev/voice-coach.md). */
    private val duck: (Boolean) -> Unit = { session?.setVolume(AudioDuck.volume) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        AudioDuck.addListener(duck)
        source = intent.getStringExtra(EXTRA_SOURCE).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val start = savedInstanceState?.getLong(EXTRA_START_MS) ?: intent.getLongExtra(EXTRA_START_MS, 0)
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        val surface = SurfaceView(this)
        root.addView(surface, flp(MATCH, MATCH, Gravity.CENTER))
        message = label("", 28, Palette.TEXT).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(message, flp(MATCH, MATCH))
        // Знизу — тонка панель доріжки (PanelService), тож кнопка «назад» — угорі.
        root.addView(button("‹ У вікно", 22, 0x99000000.toInt()) { finish() }, flp(WRAP, dp(64), Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(16)
            topMargin = dp(16)
        })
        root.setOnClickListener { toggle() }
        setContentView(root)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                surfaceHolder = holder
                session?.setSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                session?.setSurface(null)
            }
        })
        UsbVolumes.addRemovalListener(removal)
        mediaTitle = title
        openWith(PlaybackEngines.forFile(title) ?: PlaybackEngines.builtin, start, fallbackAllowed = true)
    }

    private var mediaTitle = ""

    private fun openWith(engine: PlaybackEngine, start: Long, fallbackAllowed: Boolean) {
        var self: PlaybackSession? = null
        self = engine.open(this, source, mediaTitle, if (surfaceReady) surfaceHolder?.surface else null) { s ->
            if (session !== self) return@open
            // Рушій не впорався — один раз інший (вбудований → плагін, що оголосив формат).
            val fallback = if (s.status == PlayerStatus.ERROR && fallbackAllowed) PlaybackEngines.fallbackFor(mediaTitle, engine) else null
            if (fallback != null) {
                session?.release()
                session = null
                openWith(fallback, state.positionMs, fallbackAllowed = false)
                return@open
            }
            state = s
            render()
        }
        session = self
        if (AudioDuck.ducked) self.setVolume(AudioDuck.volume)
        if (start > 0) self.seekTo(start)
        self.play()
    }

    private var surfaceHolder: SurfaceHolder? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(EXTRA_START_MS, state.positionMs)
    }

    override fun onPause() {
        super.onPause()
        session?.pausePlayback()
    }

    override fun onResume() {
        super.onResume()
        if (state.status == PlayerStatus.PAUSED) session?.play()
    }

    override fun onDestroy() {
        returnPosition = state.positionMs
        UsbVolumes.removeRemovalListener(removal)
        AudioDuck.removeListener(duck)
        session?.release()
        session = null
        PanelService.externalClosed(this)
        super.onDestroy()
    }

    private fun toggle() {
        val s = session ?: return
        if (state.status == PlayerStatus.PLAYING) s.pausePlayback() else s.play()
    }

    private fun render() {
        when (state.status) {
            PlayerStatus.ERROR -> show(state.error.orEmpty())
            PlayerStatus.PAUSED -> show("Пауза — торкніться, щоб продовжити")
            PlayerStatus.COMPLETED -> show("Кінець відео")
            PlayerStatus.PREPARING -> show("Відкриваємо…")
            else -> message.visibility = View.GONE
        }
        if (state.status == PlayerStatus.ERROR) {
            session?.release()
            session = null
        }
    }

    private fun gone() {
        session?.release()
        session = null
        state = state.copy(status = PlayerStatus.ERROR, error = "Флешку вийнято — відео зупинено.")
        render()
    }

    private fun show(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_TITLE = "title"
        const val EXTRA_START_MS = "startMs"

        @Volatile
        private var returnPosition: Long? = null

        /** Позиція, на якій вийшли з повноекранного (один раз). */
        fun takeReturnPosition(): Long? = returnPosition.also { returnPosition = null }
    }
}
