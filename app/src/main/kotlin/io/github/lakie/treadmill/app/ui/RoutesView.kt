package io.github.lakie.treadmill.app.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.console.LoadedRoute
import io.github.lakie.treadmill.app.console.RouteEntry
import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import io.github.lakie.treadmill.app.usb.MusicPlayer
import io.github.lakie.treadmill.app.usb.PlaybackEngines
import io.github.lakie.treadmill.app.usb.PlaybackSession
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.ghost.GhostText
import io.github.lakie.treadmill.console.route.RoutePhase
import io.github.lakie.treadmill.console.route.RouteText
import io.github.lakie.treadmill.console.route.RouteTimeline
import io.github.lakie.treadmill.console.route.RouteVideoDriver
import io.github.lakie.treadmill.console.route.VideoPlayerView
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.usbmedia.PlayerState
import io.github.lakie.treadmill.usbmedia.PlayerStatus
import java.io.File
import java.util.concurrent.Executors

/**
 * «Віртуальні маршрути» в центральному вікні (docs/dev/virtual-routes.md): список з флешки,
 * картка маршруту з профілем висот, екран пробігу з відео за дистанцією.
 *
 * Звідси до доріжки йде лише «Почати маршрут» / «Заминка» (дотик людини, [HumanTap]) — і то не
 * команда руху: маршрут чекає, поки людина сама запустить полотно, і веде **лише нахил**.
 * Швидкість — кнопки людини; зупинка — лише «Стоп». Відео нічого доріжці не шле.
 */
class RoutesView(private val a: Activity, private val rt: ConsoleRuntime, private val onClose: () -> Unit) {
    val view = FrameLayout(a)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = HashMap<String, Bitmap?>()

    // ---- список ----
    private val listPanel = a.vertical().apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val listMessage = a.label("", 24, Palette.TEXT_2)
    private val rows = a.vertical()

    // ---- картка ----
    private val cardPanel = a.vertical().apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val cardTitle = a.label("", 32, Palette.TEXT, bold = true)
    private val cardChart = ElevationView(a)
    private val cardSummary = a.label("", 26, Palette.TEXT)
    private val cardIncline = a.label("", 24, Palette.INCLINE)
    private val cardNotes = a.label("", 24, Palette.TEXT_2)
    private val inclineToggle = a.button("", 24, Palette.SURFACE_3, selectedBg = Palette.INCLINE) { toggleIncline() }
    private val startButton = a.button("Почати маршрут", 28, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 16) {}
    private var card: LoadedRoute? = null
    private var controlIncline = true

    // ---- пробіг ----
    private val runPanel = FrameLayout(a)
    private val surfaceView = SurfaceView(a)
    private val noVideo = a.label("Без відео — нахил за рельєфом", 28, Palette.TEXT_3).apply { gravity = Gravity.CENTER }
    private val videoMessage = a.label("", 24, Palette.TEXT).apply { gravity = Gravity.CENTER }
    private val hud = a.vertical().apply {
        setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12))
        background = rounded(0xCC0B0F14.toInt(), a.dp(16))
    }
    private val runTitle = a.label("", 26, Palette.TEXT, bold = true)
    private val runChart = ElevationView(a)
    private val runProgress = a.label("", 24, Palette.TEXT)
    private val runClimb = a.label("", 24, Palette.INCLINE, bold = true)
    private val runIncline = a.label("", 24, Palette.TEXT_2)
    private val runRate = a.label("", 22, Palette.TEXT_3)
    private val runMessage = a.label("", 24, Palette.WARN)
    private val runGhost = a.label("", 24, Palette.TEXT_2)
    private val cooldownButton = a.button("Заминка: нахил до 0 %", 24, Palette.PRIMARY, Palette.ON_PRIMARY) {}
    private val endButton = a.button("Завершити маршрут", 24) { endRoute() }
    private val closeButton = a.button("До списку", 24) { closeRun() }
    private val expandButton = a.button("Більше відео", 22) { toggleExpanded() }
    private var expanded = false

    private var mode = Mode.LIST
    private var shown = false
    private var running: LoadedRoute? = null
    private var session: PlaybackSession? = null
    private var playerState = PlayerState()
    private var driver: RouteVideoDriver? = null
    private var surfaceReady = false
    private val ticker = object : Runnable {
        override fun run() {
            tick()
            if (shown && mode == Mode.RUN) main.postDelayed(this, TICK_MS)
        }
    }

    private enum class Mode { LIST, CARD, RUN }

    init {
        // Список.
        val head = a.horizontal()
        head.addView(a.button("‹ Назад", 24) { onClose() }, lp(WRAP, a.dp(64)))
        head.space(a.dp(16))
        head.addView(a.label("Віртуальні маршрути", 30, Palette.TEXT, bold = true))
        head.fill()
        head.addView(a.button("Оновити", 24) { scan() }, lp(WRAP, a.dp(64)))
        listPanel.addView(head)
        listPanel.addView(listMessage, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        listPanel.addView(ScrollView(a).apply { addView(rows) }, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12) })
        view.addView(listPanel, flp(MATCH, MATCH))

        // Картка.
        val cardHead = a.horizontal()
        cardHead.addView(a.button("‹ До списку", 24) { show(Mode.LIST) }, lp(WRAP, a.dp(64)))
        cardHead.space(a.dp(16))
        cardHead.addView(cardTitle, lp(0, WRAP, 1f))
        cardPanel.addView(cardHead)
        cardPanel.addView(cardChart, lp(MATCH, a.dp(240)).apply { topMargin = a.dp(16) })
        cardPanel.addView(cardSummary, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        cardPanel.addView(cardIncline, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        cardPanel.addView(cardNotes, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val cardActions = a.horizontal()
        cardActions.addView(inclineToggle, lp(WRAP, a.dp(80)))
        cardActions.space(a.dp(16))
        // Привид: попереднє проходження цього маршруту (за дистанцією сесії).
        cardActions.addView(GhostChooser.button(a, rt) { card?.files?.id }, lp(WRAP, a.dp(80)))
        cardActions.fill()
        cardActions.addView(startButton, lp(a.dp(360), a.dp(96)))
        cardPanel.addView(View(a), lp(MATCH, 0, 1f))
        cardPanel.addView(cardActions, lp(MATCH, WRAP))
        // «Почати маршрут» лише дозволяє маршруту вести нахил; рух запускає сама людина.
        startButton.onHumanTap(filterObscured = true) { tap -> startRoute(tap) }
        view.addView(cardPanel, flp(MATCH, MATCH))

        // Пробіг.
        runPanel.setBackgroundColor(0xFF000000.toInt())
        runPanel.addView(surfaceView, flp(MATCH, MATCH))
        runPanel.addView(noVideo, flp(MATCH, MATCH))
        runPanel.addView(videoMessage, flp(MATCH, WRAP, Gravity.CENTER))
        val hudHead = a.horizontal()
        hudHead.addView(runTitle, lp(0, WRAP, 1f))
        hudHead.addView(expandButton, lp(WRAP, a.dp(64)))
        hud.addView(hudHead)
        hud.addView(runChart, lp(MATCH, a.dp(96)).apply { topMargin = a.dp(8) })
        val texts = a.horizontal(Gravity.TOP)
        val left = a.vertical()
        left.addView(runProgress)
        left.addView(runClimb, lp(WRAP, WRAP).apply { topMargin = a.dp(6) })
        left.addView(runMessage, lp(WRAP, WRAP).apply { topMargin = a.dp(6) })
        val right = a.vertical(Gravity.END)
        right.addView(runIncline)
        right.addView(runRate, lp(WRAP, WRAP).apply { topMargin = a.dp(6) })
        right.addView(runGhost, lp(WRAP, WRAP).apply { topMargin = a.dp(6) })
        texts.addView(left, lp(0, WRAP, 1f))
        texts.addView(right, lp(WRAP, WRAP))
        hud.addView(texts, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        val actions = a.horizontal()
        actions.addView(cooldownButton, lp(WRAP, a.dp(72)))
        actions.fill()
        actions.addView(closeButton, lp(WRAP, a.dp(72)))
        actions.space(a.dp(12))
        actions.addView(endButton, lp(WRAP, a.dp(72)))
        hud.addView(actions, lp(MATCH, WRAP).apply { topMargin = a.dp(8) })
        cooldownButton.onHumanTap(filterObscured = true) { tap -> Results.toast(a, rt.cooldownRoute(tap)) ; render() }
        runPanel.addView(hud, flp(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(a.dp(12), 0, a.dp(12), a.dp(12)) })
        view.addView(runPanel, flp(MATCH, MATCH))

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                session?.setSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                session?.setSurface(null)
            }
        })
        show(Mode.LIST)
    }

    fun onShow() {
        shown = true
        // Маршрут іде (наприклад, повернулися з іншої сторінки) — одразу екран пробігу.
        val cur = rt.routes.current
        if (rt.routes.status.active && cur != null) openRun(cur) else if (mode == Mode.LIST) scan()
        if (mode == Mode.RUN) {
            main.removeCallbacks(ticker)
            main.post(ticker)
        }
    }

    fun onHide() {
        shown = false
        main.removeCallbacks(ticker)
        // Відео без екрана не грає; маршрут (нахил) іде далі — він у ConsoleRuntime.
        session?.pausePlayback()
    }

    /** Оновлення стану доріжки (з `MediaPage.render`). */
    fun render() {
        if (mode == Mode.CARD) renderCard()
        if (mode == Mode.RUN) renderRun()
    }

    // ---------------------------------------------------------------- список

    private fun scan() {
        listMessage.text = "Шукаємо маршрути в папці «Routes» на флешці…"
        rt.routes.scan { list -> renderList(list) }
    }

    private fun renderList(list: List<RouteEntry>) {
        rows.removeAllViews()
        listMessage.text = if (list.isEmpty()) {
            "Маршрутів не знайдено. Покладіть у папку «Routes» на флешці відео й трек з однаковою назвою: " +
                "«Карпати.mp4» + «Карпати.gpx» (або .tcx). Як підготувати — docs/dev/virtual-routes.md."
        } else {
            "Відео маршруту йде у вашому темпі, нахил — за рельєфом (у межах ліміту профілю). Швидкість — ваша."
        }
        for (e in list) rows.addView(row(e), lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
    }

    private fun row(e: RouteEntry): View {
        val r = a.horizontal().apply {
            setPadding(a.dp(12), a.dp(12), a.dp(16), a.dp(12))
            background = rounded(Palette.SURFACE_2, a.dp(16))
            minimumHeight = a.dp(132)
        }
        val thumb = ImageView(a).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Palette.SURFACE_3, a.dp(8))
        }
        r.addView(thumb, lp(a.dp(192), a.dp(108)))
        loadThumb(e, thumb)
        val texts = a.vertical()
        val route = e.route
        texts.addView(a.label(route?.title ?: e.files.baseName, 28, Palette.TEXT, bold = true))
        val second = when {
            route == null -> e.problem ?: "Трек не підходить"
            e.files.video == null -> RouteText.summary(route.profile) + " · без відео"
            else -> RouteText.summary(route.profile)
        }
        texts.addView(a.label(second, 24, if (route == null) Palette.WARN else Palette.TEXT_2), lp(WRAP, WRAP).apply { topMargin = a.dp(6) })
        r.addView(texts, lp(0, WRAP, 1f).apply { leftMargin = a.dp(16) })
        if (route != null) {
            r.isClickable = true
            r.setOnClickListener { openCard(route) }
        }
        return r
    }

    /** Мініатюра: обкладинка (`назва.jpg`) або кадр відео на 10-й секунді. У фоні. */
    private fun loadThumb(e: RouteEntry, into: ImageView) {
        val key = e.files.id
        if (thumbs.containsKey(key)) {
            thumbs[key]?.let(into::setImageBitmap)
            return
        }
        io.execute {
            val bmp = try {
                e.files.cover?.let { decodeSmall(it) } ?: e.files.video?.let { frameOf(it) }
            } catch (_: RuntimeException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            main.post {
                thumbs[key] = bmp
                if (bmp != null) into.setImageBitmap(bmp)
            }
        }
    }

    private fun decodeSmall(path: String): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= THUMB_W) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun frameOf(path: String): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(path)
            val frame = r.getFrameAtTime(THUMB_AT_US, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            if (frame.width <= THUMB_W) return frame
            Bitmap.createScaledBitmap(frame, THUMB_W, THUMB_W * frame.height / frame.width, true).also { if (it !== frame) frame.recycle() }
        } finally {
            r.release()
        }
    }

    // ---------------------------------------------------------------- картка

    private fun openCard(r: LoadedRoute) {
        card = r
        controlIncline = r.profile.hasElevation
        show(Mode.CARD)
    }

    private fun renderCard() {
        val r = card ?: return
        val limit = rt.profiles.limits().maxInclinePercent
        cardTitle.text = r.title
        cardChart.setRoute(r.profile, limit)
        cardSummary.text = RouteText.summary(r.profile)
        cardIncline.text = RouteText.inclineNote(r.profile, limit)
        val notes = ArrayList<String>()
        r.sidecar.description?.let { notes += it }
        if (r.files.video == null) notes += "Відео немає — лише нахил за рельєфом."
        else if (!r.profile.hasTime) notes += "У треку немає часу — відео піде рівномірно за дистанцією."
        notes += "Старт — як завжди, кнопкою «Старт»; швидкість змінюєте ви. Ручна зміна нахилу ставить маршрут на паузу."
        cardNotes.text = notes.joinToString("\n")
        inclineToggle.visibility = if (r.profile.hasElevation) View.VISIBLE else View.GONE
        inclineToggle.isSelected = controlIncline
        inclineToggle.text = if (controlIncline) "Нахил за рельєфом: так" else "Нахил за рельєфом: ні"
        val busy = rt.programs.status.active || rt.routes.status.active
        startButton.setActive(!busy && rt.telemetry.belt != Belt.UNKNOWN)
    }

    private fun toggleIncline() {
        controlIncline = !controlIncline
        renderCard()
    }

    private fun startRoute(tap: HumanTap) {
        val r = card ?: return
        val code = rt.startRoute(tap, r, controlIncline)
        Results.toast(a, code)
        if (code == TreadmillApi.RESULT_OK) openRun(r)
    }

    // ---------------------------------------------------------------- пробіг

    private fun openRun(r: LoadedRoute) {
        if (running?.files?.id != r.files.id || session == null) {
            closeVideo()
            running = r
            openVideo(r)
        }
        show(Mode.RUN)
        runChart.setRoute(r.profile, rt.profiles.limits().maxInclinePercent)
        if (shown) {
            main.removeCallbacks(ticker)
            main.post(ticker)
        }
    }

    private fun openVideo(r: LoadedRoute) {
        val path = r.files.video
        noVideo.visibility = if (path == null) View.VISIBLE else View.GONE
        surfaceView.visibility = if (path == null) View.GONE else View.VISIBLE
        videoMessage.visibility = View.GONE
        driver = null
        playerState = PlayerState()
        if (path == null) return
        MusicPlayer.pausePlayback()
        val name = File(path).name
        val engine = PlaybackEngines.forFile(name) ?: PlaybackEngines.builtin
        Diag.log("route", "відео маршруту: ${engine.id}")
        var self: PlaybackSession? = null
        self = engine.open(a, path, r.title, if (surfaceReady) surfaceView.holder.surface else null) { s ->
            if (session !== self) return@open
            playerState = s
            if (s.status == PlayerStatus.ERROR) {
                videoMessage.text = s.error ?: "Відео не відтворюється — маршрут іде далі без нього"
                videoMessage.visibility = View.VISIBLE
            }
        }
        session = self
    }

    private fun closeVideo() {
        session?.release()
        session = null
        driver = null
        playerState = PlayerState()
    }

    private fun tick() {
        val r = running ?: return
        val s = session
        val ps = playerState
        if (s != null && ps.status != PlayerStatus.ERROR && ps.status != PlayerStatus.PREPARING) {
            // Тривалість відома лише після підготовки: тоді й рахуємо відповідність дистанція → кадр.
            val d = driver ?: RouteVideoDriver(RouteTimeline(r.profile, r.videoOffsetMs, ps.durationMs.takeIf { it > 0 })).also { driver = it }
            val t = rt.telemetry
            val cmd = d.tick(
                SystemClock.uptimeMillis(), rt.routes.status, t.speedTenthsKmh, t.belt == Belt.MOVING,
                VideoPlayerView(ready = true, playing = ps.status == PlayerStatus.PLAYING, positionMs = ps.positionMs),
            )
            if (cmd != null) {
                cmd.seekToMs?.let { s.seekTo(it) }
                cmd.rate?.let { if (!s.setRate(it.toFloat())) d.rateRefused() }
                val playing = ps.status == PlayerStatus.PLAYING
                if (cmd.play && !playing && ps.status != PlayerStatus.COMPLETED) s.play()
                if (!cmd.play && playing) s.pausePlayback()
            }
        }
        renderRun()
    }

    private fun renderRun() {
        val r = running ?: return
        val st = rt.routes.status
        val ours = st.routeId == r.files.id
        runTitle.text = r.title
        val limit = rt.profiles.limits().maxInclinePercent
        if (ours) {
            runChart.setPosition((st.distanceMeters / r.profile.totalMeters).toFloat())
            runProgress.text = RouteText.progress(st)
            runClimb.text = RouteText.climbAhead(st.climbAhead, limit).orEmpty()
            runIncline.text = when {
                !st.inclineControl -> "Нахил: вручну"
                st.clippedNow -> "Нахил ${st.targetIncline} % (рельєф ${st.routeIncline} %, ліміт)"
                else -> "Нахил ${st.targetIncline} %"
            }
        }
        val ghost = rt.ghost.status
        runGhost.text = ghost?.let(GhostText::line).orEmpty()
        runGhost.visibility = if (ghost != null) View.VISIBLE else View.GONE
        val d = driver
        runRate.text = if (d != null && session != null) RouteText.rate(d.rate, d.mode) else ""
        runMessage.text = when {
            st.phase == RoutePhase.ARMED -> "Натисніть «Старт» — маршрут піде разом з полотном"
            ours -> st.message.orEmpty()
            else -> "Маршрут завершено"
        }
        val active = ours && st.active
        cooldownButton.visibility = if (ours && (st.phase == RoutePhase.FINISHED || st.phase == RoutePhase.RUNNING || st.phase == RoutePhase.PAUSED) && st.inclineControl && rt.telemetry.belt == Belt.MOVING) View.VISIBLE else View.GONE
        cooldownButton.text = if (st.phase == RoutePhase.FINISHED) "Заминка: нахил до 0 %" else "Заминка зараз"
        endButton.visibility = if (active) View.VISIBLE else View.GONE
        closeButton.visibility = if (active) View.GONE else View.VISIBLE
        runChart.visibility = if (expanded) View.GONE else View.VISIBLE
        expandButton.text = if (expanded) "Більше даних" else "Більше відео"
    }

    private fun toggleExpanded() {
        expanded = !expanded
        renderRun()
    }

    /** «Завершити маршрут»: нахил лишається, де є, полотно їде далі — зупинка лише «Стоп». */
    private fun endRoute() {
        rt.cancelRoute()
        session?.pausePlayback()
        renderRun()
    }

    private fun closeRun() {
        if (rt.routes.status.active) return
        main.removeCallbacks(ticker)
        closeVideo()
        running = null
        rt.routes.forget()
        show(Mode.LIST)
        scan()
    }

    private fun show(m: Mode) {
        mode = m
        listPanel.visibility = if (m == Mode.LIST) View.VISIBLE else View.GONE
        cardPanel.visibility = if (m == Mode.CARD) View.VISIBLE else View.GONE
        runPanel.visibility = if (m == Mode.RUN) View.VISIBLE else View.GONE
        render()
    }

    private companion object {
        const val TICK_MS = 250L
        const val THUMB_W = 384
        const val THUMB_AT_US = 10_000_000L
    }
}
