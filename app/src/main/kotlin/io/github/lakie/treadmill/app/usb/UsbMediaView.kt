package io.github.lakie.treadmill.app.usb

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.lakie.treadmill.app.export.StoragePermission
import io.github.lakie.treadmill.app.panel.PanelService
import io.github.lakie.treadmill.app.ui.MATCH
import io.github.lakie.treadmill.app.ui.Palette
import io.github.lakie.treadmill.app.ui.WRAP
import io.github.lakie.treadmill.app.ui.button
import io.github.lakie.treadmill.app.ui.dp
import io.github.lakie.treadmill.app.ui.fill
import io.github.lakie.treadmill.app.ui.flp
import io.github.lakie.treadmill.app.ui.horizontal
import io.github.lakie.treadmill.app.ui.label
import io.github.lakie.treadmill.app.ui.lp
import io.github.lakie.treadmill.app.ui.rounded
import io.github.lakie.treadmill.app.ui.space
import io.github.lakie.treadmill.app.ui.vertical
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.usbmedia.FileLister
import io.github.lakie.treadmill.usbmedia.MediaKind
import io.github.lakie.treadmill.usbmedia.MediaNode
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import io.github.lakie.treadmill.usbmedia.Removal
import io.github.lakie.treadmill.usbmedia.Volume
import java.io.File
import java.util.concurrent.Executors

/**
 * «Флешка» в центральному вікні (docs/dev/usb-media.md): броузер тек із фільтром медіа, відео у
 * вікні (права смуга показників і нижня смуга лишаються — як стрім у «Медіа»), повноекранне відео
 * з тонкою панеллю доріжки ([UsbVideoActivity]). Музика — у [MusicPlayer] (грає у фоні).
 *
 * Жодного доступу до доріжки: лише файли, Surface і звук (тест-сторож у :usb-media).
 */
class UsbMediaView(private val a: Activity, private val onClose: () -> Unit) {
    val view = FrameLayout(a)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    // Броузер
    private val browser = a.vertical().apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val volumeRow = a.horizontal()
    private val pathLabel = a.label("", 22, Palette.TEXT_3)
    private val upButton = a.button("‹ Вгору", 22) { up() }
    private val playFolder = a.button("▶ Відтворити теку", 22, Palette.PRIMARY, Palette.ON_PRIMARY) { playFolder() }
    private val list = a.vertical()
    private val empty = a.vertical(Gravity.CENTER)
    private val emptyTitle = a.label("", 32, Palette.TEXT, bold = true).apply { gravity = Gravity.CENTER }
    private val emptyText = a.label("", 22, Palette.TEXT_2).apply { gravity = Gravity.CENTER }
    private val emptyAction = a.button("", 24) { emptyActionClicked() }

    // Відео у вікні
    private val videoPanel = a.vertical().apply { setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12)) }
    private val videoBox = FrameLayout(a).apply { background = rounded(0xFF000000.toInt(), a.dp(20)) }
    private val surfaceView = SurfaceView(a)
    private val videoTitle = a.label("", 22, Palette.TEXT_2).apply { maxLines = 1 }
    private val videoMessage = a.label("", 26, Palette.TEXT).apply { gravity = Gravity.CENTER }
    private val videoTime = a.label("", 22, Palette.TEXT_2)
    private val videoToggle = a.button("⏸", 28) { toggleVideo() }
    private val retryButton = a.button("", 24, Palette.PRIMARY, Palette.ON_PRIMARY) { retryWithFallback() }
    private var videoEngine: PlaybackEngine? = null
    private var videoFallback: PlaybackEngine? = null

    private var volume: Volume? = null
    private var dir: File? = null
    private var nodes: List<MediaNode> = emptyList()
    private var video: PlaybackSession? = null
    private var videoNode: MediaNode? = null
    private var videoState = PlayerState()
    private var surfaceReady = false
    private var shown = false
    private var loadSeq = 0

    private val volumesChanged: () -> Unit = { onVolumes() }
    private val musicChanged: () -> Unit = { renderList() }

    init {
        val head = a.horizontal()
        head.addView(a.button("‹ Медіа", 22) { onClose() }, lp(WRAP, a.dp(64)))
        head.space(a.dp(16))
        head.addView(volumeRow, lp(0, WRAP, 1f))
        browser.addView(head)
        val nav = a.horizontal()
        nav.addView(upButton, lp(WRAP, a.dp(60)))
        nav.space(a.dp(16))
        nav.addView(pathLabel, lp(0, WRAP, 1f))
        nav.addView(playFolder, lp(WRAP, a.dp(60)))
        browser.addView(nav, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        val scroll = ScrollView(a).apply { addView(list) }
        browser.addView(scroll, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12) })
        empty.addView(emptyTitle)
        empty.addView(emptyText, lp(WRAP, WRAP).apply { topMargin = a.dp(16); bottomMargin = a.dp(24) })
        empty.addView(emptyAction, lp(WRAP, a.dp(80)))
        browser.addView(empty, lp(MATCH, 0, 1f))
        view.addView(browser, flp(MATCH, MATCH))

        val vhead = a.horizontal()
        vhead.addView(a.button("‹ До списку", 22) { closeVideo() }, lp(WRAP, a.dp(60)))
        vhead.space(a.dp(16))
        vhead.addView(videoTitle, lp(0, WRAP, 1f))
        vhead.addView(a.button("⛶ На весь екран", 22) { fullscreen() }, lp(WRAP, a.dp(60)))
        videoPanel.addView(vhead)
        videoBox.addView(surfaceView, flp(MATCH, MATCH))
        videoBox.addView(videoMessage, flp(MATCH, MATCH))
        videoBox.addView(retryButton, flp(WRAP, a.dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = a.dp(32) })
        retryButton.visibility = View.GONE
        videoPanel.addView(videoBox, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12) })
        val controls = a.horizontal()
        controls.addView(a.button("−10 с", 22) { seekBy(-10_000) }, lp(WRAP, a.dp(64)))
        controls.space(a.dp(12))
        controls.addView(videoToggle, lp(a.dp(96), a.dp(64)))
        controls.space(a.dp(12))
        controls.addView(a.button("+10 с", 22) { seekBy(10_000) }, lp(WRAP, a.dp(64)))
        controls.space(a.dp(24))
        controls.addView(videoTime)
        controls.fill()
        controls.addView(a.button("−", 26) { MusicPlayer.volumeStep(a, false) }, lp(a.dp(64), a.dp(64)))
        controls.space(a.dp(8))
        controls.addView(a.button("+", 26) { MusicPlayer.volumeStep(a, true) }, lp(a.dp(64), a.dp(64)))
        videoPanel.addView(controls, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        view.addView(videoPanel, flp(MATCH, MATCH))
        videoPanel.visibility = View.GONE

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                video?.setSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                video?.setSurface(null)
            }
        })
        UsbVolumes.addRemovalListener { path -> onVolumeGone(path) }
    }

    fun onShow() {
        shown = true
        UsbVolumes.addListener(volumesChanged)
        MusicPlayer.addListener(musicChanged)
        UsbVolumes.refresh(a)
        // Повернулися з повноекранного: знову у вікні, з тієї ж позиції, на паузі.
        UsbVideoActivity.takeReturnPosition()?.let { pos -> videoNode?.let { openVideo(it, pos, autoplay = false) } }
        onVolumes()
    }

    fun onHide() {
        shown = false
        UsbVolumes.removeListener(volumesChanged)
        MusicPlayer.removeListener(musicChanged)
        video?.pausePlayback()
    }

    // ---- носії й теки ----

    private fun onVolumes() {
        if (!shown) return
        val vols = UsbVolumes.volumes
        volumeRow.removeAllViews()
        if (vols.size > 1) {
            vols.forEach { v ->
                val b = a.button(v.label, 20, if (v == volume) Palette.SURFACE_3 else Palette.SURFACE_2) { openVolume(v) }
                volumeRow.addView(b, lp(WRAP, a.dp(56)).apply { rightMargin = a.dp(8) })
            }
        }
        val cur = volume
        if (cur == null || vols.none { it.path == cur.path }) {
            volume = null
            dir = null
            nodes = emptyList()
            vols.firstOrNull()?.let { openVolume(it) } ?: renderList()
        } else {
            renderList()
        }
    }

    private fun openVolume(v: Volume) {
        volume = v
        if (!v.readable && !StoragePermission.granted(a)) {
            nodes = emptyList()
            renderList()
            return
        }
        load(File(v.path))
    }

    private fun load(d: File) {
        dir = d
        val seq = ++loadSeq
        pathLabel.text = "Читаємо…"
        // Перелік теки — у фоні: на повільній флешці велика тека читається секундами.
        io.execute {
            val result = FileLister.list(d) { name -> PlaybackEngines.kindOf(name) }
            main.post {
                if (seq != loadSeq) return@post
                nodes = result
                renderList()
            }
        }
    }

    private fun up() {
        val d = dir ?: return
        val root = volume?.path ?: return
        if (d.path == root) return
        d.parentFile?.let { load(it) }
    }

    private fun renderList() {
        if (!shown) return
        val v = volume
        val needPermission = !StoragePermission.granted(a)
        val showEmpty = v == null || (needPermission && nodes.isEmpty())
        empty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        list.visibility = if (showEmpty) View.GONE else View.VISIBLE
        when {
            v == null -> {
                emptyTitle.text = "Флешку не знайдено"
                emptyText.text = "Вставте флешку в USB-вхід доріжки. Якщо вона вставлена, а тут порожньо, — " +
                    "перевірте «Налаштування › Діагностика › Носії».\n${UsbVolumes.diagnostics().lineSequence().first()}"
                emptyAction.text = "Шукати знову"
            }
            needPermission && nodes.isEmpty() -> {
                emptyTitle.text = "Потрібен доступ до файлів"
                emptyText.text = "Щоб показати музику й відео з флешки, дозвольте застосунку читати файли."
                emptyAction.text = "Дозволити"
            }
        }
        val d = dir
        pathLabel.text = if (v != null && d != null) v.label + d.path.removePrefix(v.path).ifEmpty { "" } else ""
        upButton.visibility = if (d != null && v != null && d.path != v.path) View.VISIBLE else View.INVISIBLE
        playFolder.visibility = if (FileLister.tracks(nodes).isNotEmpty()) View.VISIBLE else View.GONE
        list.removeAllViews()
        if (!showEmpty && nodes.isEmpty()) {
            list.addView(a.label("У цій теці немає музики чи відео.", 24, Palette.TEXT_3))
        }
        val playing = MusicPlayer.current?.id
        nodes.forEach { n -> list.addView(row(n, n.id == playing), lp(MATCH, a.dp(72)).apply { bottomMargin = a.dp(8) }) }
    }

    private fun row(n: MediaNode, playing: Boolean): View {
        val icon = when {
            // Без emoji: на Android 6 вони малюються кольоровими й різного розміру.
            n.isDir -> "▸"
            n.kind == MediaKind.VIDEO -> "▣"
            playing -> "▶"
            else -> "♫"
        }
        val b: TextView = a.button("$icon  ${n.name}", 24, if (playing) Palette.SURFACE_3 else Palette.SURFACE_2) { open(n) }
        b.gravity = Gravity.CENTER_VERTICAL
        b.setPadding(a.dp(20), 0, a.dp(20), 0)
        b.maxLines = 1
        b.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        return b
    }

    private fun open(n: MediaNode) {
        when {
            n.isDir -> load(File(n.id))
            n.kind == MediaKind.VIDEO -> openVideo(n)
            else -> {
                val tracks = FileLister.tracks(nodes)
                MusicPlayer.playAll(a, tracks, tracks.indexOf(n).coerceAtLeast(0))
            }
        }
    }

    private fun playFolder() {
        val tracks = FileLister.tracks(nodes)
        if (tracks.isNotEmpty()) MusicPlayer.playAll(a, tracks, 0)
    }

    private fun emptyActionClicked() {
        when (emptyAction.text.toString()) {
            "Дозволити" -> StoragePermission.request(a) { granted ->
                if (granted) {
                    UsbVolumes.refresh(a)
                    volume?.let { openVolume(it) }
                } else {
                    Toast.makeText(a, "Без дозволу файли флешки не показати", Toast.LENGTH_LONG).show()
                }
            }
            else -> UsbVolumes.refresh(a)
        }
    }

    // ---- відео ----

    private fun openVideo(n: MediaNode, startMs: Long = 0, autoplay: Boolean = true, engineOverride: PlaybackEngine? = null) {
        MusicPlayer.pausePlayback()
        closeVideoSession()
        videoNode = n
        videoTitle.text = n.name
        videoMessage.text = "Відкриваємо…"
        videoMessage.visibility = View.VISIBLE
        browser.visibility = View.GONE
        videoPanel.visibility = View.VISIBLE
        Diag.log("media", "відео у вікні")
        val engine = engineOverride ?: PlaybackEngines.forFile(n.name) ?: PlaybackEngines.builtin
        videoEngine = engine
        videoFallback = null
        var self: PlaybackSession? = null
        self = engine.open(a, n.id, n.name, if (surfaceReady) surfaceView.holder.surface else null) { s ->
            if (video !== self) return@open
            videoState = s
            renderVideo()
        }
        video = self
        if (startMs > 0) self.seekTo(startMs)
        if (autoplay) self.play()
        renderVideo()
    }

    private fun renderVideo() {
        val s = videoState
        // Рушій не впорався — запропонувати плагін, що оголосив цей формат.
        val failedNode = videoNode
        val failedEngine = videoEngine
        if (s.status == PlayerStatus.ERROR && videoFallback == null && failedNode != null && failedEngine != null) {
            videoFallback = PlaybackEngines.fallbackFor(failedNode.name, failedEngine)
        }
        val fb = videoFallback
        retryButton.visibility = if (s.status == PlayerStatus.ERROR && fb != null) View.VISIBLE else View.GONE
        if (fb != null) retryButton.text = "Спробувати плагіном «${fb.name}»"
        videoToggle.text = if (s.status == PlayerStatus.PLAYING) "⏸" else "▶"
        videoTime.text = if (s.durationMs > 0) "${time(s.positionMs)} / ${time(s.durationMs)}" else ""
        when (s.status) {
            PlayerStatus.ERROR -> {
                videoMessage.text = s.error
                videoMessage.visibility = View.VISIBLE
                video?.release()
                video = null
            }
            PlayerStatus.PREPARING -> {
                videoMessage.text = "Відкриваємо…"
                videoMessage.visibility = View.VISIBLE
            }
            PlayerStatus.COMPLETED -> {
                videoMessage.text = "Кінець відео"
                videoMessage.visibility = View.VISIBLE
            }
            else -> videoMessage.visibility = View.GONE
        }
    }

    private fun retryWithFallback() {
        val n = videoNode ?: return
        val f = videoFallback ?: return
        openVideo(n, videoState.positionMs, engineOverride = f)
    }

    private fun toggleVideo() {
        val v = video
        val n = videoNode
        when {
            v == null && n != null -> openVideo(n)
            v == null -> Unit
            videoState.status == PlayerStatus.COMPLETED -> {
                v.seekTo(0)
                v.play()
            }
            videoState.status == PlayerStatus.PLAYING -> v.pausePlayback()
            else -> v.play()
        }
    }

    private fun seekBy(deltaMs: Long) {
        val v = video ?: return
        val target = (videoState.positionMs + deltaMs).coerceIn(0, maxOf(0, videoState.durationMs - 1_000))
        v.seekTo(target)
    }

    private fun fullscreen() {
        val n = videoNode ?: return
        val pos = videoState.positionMs
        closeVideoSession()
        val intent = Intent(a, UsbVideoActivity::class.java)
            .putExtra(UsbVideoActivity.EXTRA_SOURCE, n.id)
            .putExtra(UsbVideoActivity.EXTRA_TITLE, n.name)
            .putExtra(UsbVideoActivity.EXTRA_START_MS, pos)
        PanelService.externalOpened(a, "Відео з флешки", intent)
        a.startActivity(intent)
        // Один декодер за раз: вікно порожнє, доки грає повноекранне ([onShow] відкриє знову).
        videoMessage.text = "Відео на весь екран"
        videoMessage.visibility = View.VISIBLE
    }

    private fun closeVideo() {
        closeVideoSession()
        videoNode = null
        videoPanel.visibility = View.GONE
        browser.visibility = View.VISIBLE
        renderList()
    }

    private fun closeVideoSession() {
        video?.release()
        video = null
        videoState = PlayerState()
    }

    /** Флешку вийняли: відео з неї зупинити й повернутися до порожнього списку. І більше нічого. */
    private fun onVolumeGone(path: String?) {
        val n = videoNode
        if (n != null && Removal.affects(n.id, path)) {
            closeVideoSession()
            videoState = PlayerState(PlayerStatus.ERROR, error = "Флешку вийнято — відео зупинено.")
            renderVideo()
        }
        val d = dir
        if (d != null && Removal.affects(d.path, path)) {
            nodes = emptyList()
            dir = null
            volume = null
        }
    }

    private fun time(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
