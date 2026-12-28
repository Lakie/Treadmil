package io.github.lakie.treadmill.app.ui

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.usb.MusicPlayer
import io.github.lakie.treadmill.app.usb.UsbMediaView
import io.github.lakie.treadmill.app.usb.UsbVolumes
import io.github.lakie.treadmill.companion.CompanionClient
import io.github.lakie.treadmill.companion.CompanionConfig
import io.github.lakie.treadmill.companion.CompanionState
import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.LinkState
import io.github.lakie.treadmill.console.CenterContent
import io.github.lakie.treadmill.console.CompanionLink
import io.github.lakie.treadmill.console.CompanionLogic
import io.github.lakie.treadmill.console.CompanionUi
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.StreamVisibility

/**
 * «Медіа» (5.8, 5.8b): вибір застосунку. Нативні застосунки відкриваються на весь екран з тонкою
 * панеллю (`ExternalApp`). Стрім з компаньйона в центральному вікні (`CompanionStream`) — лише
 * за прапорцем `companion.enabled`; стани «не під'єднано» / «з'єднується» / «немає сигналу»
 * (макети 19, 19b) на доріжку не впливають.
 */
class MediaPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view = FrameLayout(a)
    private val chooser = a.vertical().apply { setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24)) }
    private val companionTile = a.button("YouTube з компаньйона\nстрім у цьому вікні", 26, Palette.SURFACE_2, radiusDp = 20) { openCompanion() }
    private val streamBox = FrameLayout(a).apply { background = rounded(0xFF000000.toInt(), a.dp(20)) }
    private val streamMessage = a.vertical(Gravity.CENTER)
    private val streamTitle = a.label("", 36, Palette.TEXT, bold = true).apply { gravity = Gravity.CENTER }
    private val streamText = a.label("", 26, Palette.TEXT_2).apply { gravity = Gravity.CENTER }
    private val streamAction = a.button("", 26) { streamActionClicked() }
    private val audioChip = a.button("", 22, Palette.SURFACE_3) { toggleAudio() }
    private var content: CenterContent = CenterContent.Media
    /** «Флешка» (docs/dev/usb-media.md) — поверх вибору застосунків у цьому ж вікні. */
    private val usb = UsbMediaView(a) { closeUsb() }
    private var usbOpen = false
    /** «Віртуальні маршрути» (docs/dev/virtual-routes.md) — теж поверх вибору, у цьому ж вікні. */
    private val routes = RoutesView(a, rt) { closeRoutes() }
    private val routesTile = a.button("Віртуальні маршрути\nвідео й рельєф з флешки", 26, Palette.SURFACE_2, radiusDp = 20) { openRoutes() }
    private var routesOpen = false
    private var client: CompanionClient? = null
    private var companion: CompanionState? = null
    private var overlayDenied = false

    /** Межі, з якими стрім зараз показано; null — сховано. */
    private var shownBounds: IntArray? = null

    init {
        chooser.addView(a.label("Застосунок відкриється на весь екран, знизу — тонка панель зі швидкістю і «Стоп».", 24, Palette.TEXT_3))
        val grid = a.horizontal(Gravity.NO_GRAVITY)
        val home = shell.page(Page.HOME) as? HomePage
        Apps.tiles(a).filter { !it.isAllApps }.forEachIndexed { i, t ->
            val v = home?.appTile(t) ?: a.button(t.label) { Apps.open(a, t) }
            grid.addView(v, lp(0, a.dp(160), 1f).apply { if (i > 0) leftMargin = a.dp(16) })
        }
        chooser.addView(grid, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        val extra = a.horizontal(Gravity.NO_GRAVITY)
        extra.addView(routesTile, lp(a.dp(480), a.dp(160)))
        extra.addView(companionTile, lp(a.dp(480), a.dp(160)).apply { leftMargin = a.dp(16) })
        chooser.addView(extra, lp(MATCH, WRAP).apply { topMargin = a.dp(24) })
        view.addView(chooser, flp(MATCH, MATCH))

        val stream = a.vertical().apply { setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(16)) }
        val head = a.horizontal()
        head.addView(a.button("‹ До графіка", 24) { closeCompanion(); shell.navigate(Page.WORKOUT) }, lp(WRAP, a.dp(64)))
        head.space(a.dp(16))
        head.addView(a.label("YouTube · Стрім із компаньйона · 720p · дотики пересилаються", 22, Palette.TEXT_3))
        head.fill()
        head.addView(audioChip, lp(WRAP, a.dp(64)))
        stream.addView(head)
        streamMessage.addView(streamTitle)
        streamMessage.addView(streamText, lp(WRAP, WRAP).apply { topMargin = a.dp(16); bottomMargin = a.dp(32) })
        streamMessage.addView(streamAction, lp(WRAP, a.dp(88)))
        streamBox.addView(streamMessage, flp(MATCH, MATCH))
        stream.addView(streamBox, lp(MATCH, 0, 1f).apply { topMargin = a.dp(12) })
        view.addView(stream, flp(MATCH, MATCH))
        stream.visibility = View.GONE
        streamBox.tag = stream
        view.addView(usb.view, flp(MATCH, MATCH))
        usb.view.visibility = View.GONE
        view.addView(routes.view, flp(MATCH, MATCH))
        routes.view.visibility = View.GONE
        UsbVolumes.start(a)
        MusicPlayer.init(a)
        io.github.lakie.treadmill.app.plugin.MediaPlugins.init(a)
    }

    /** Плитка «Флешка» (лаунчер або цей вибір). */
    fun openUsb() {
        if (content == CenterContent.CompanionStream) closeCompanion()
        if (routesOpen) closeRoutes()
        usbOpen = true
        usb.view.visibility = View.VISIBLE
        if (view.isShown) usb.onShow()
        render()
    }

    /** Плитка «Віртуальні маршрути». */
    fun openRoutes() {
        if (content == CenterContent.CompanionStream) closeCompanion()
        if (usbOpen) closeUsb()
        routesOpen = true
        routes.view.visibility = View.VISIBLE
        if (view.isShown) routes.onShow()
        render()
    }

    private fun closeRoutes() {
        routesOpen = false
        routes.onHide()
        routes.view.visibility = View.GONE
        render()
    }

    private fun closeUsb() {
        usbOpen = false
        usb.onHide()
        usb.view.visibility = View.GONE
        render()
    }

    private val streamPanel: View get() = streamBox.tag as View

    override fun render() {
        companionTile.visibility = if (rt.features.companionEnabled) View.VISIBLE else View.GONE
        if (content == CenterContent.CompanionStream && !rt.features.companionEnabled) closeCompanion()
        val streaming = content == CenterContent.CompanionStream
        chooser.visibility = if (streaming || usbOpen || routesOpen) View.GONE else View.VISIBLE
        streamPanel.visibility = if (streaming) View.VISIBLE else View.GONE
        if (streaming) renderCompanion()
        if (routesOpen) routes.render()
    }

    override fun onHide() {
        if (usbOpen) usb.onHide()
        if (routesOpen) routes.onHide()
        shownBounds = null
        client?.hide()
    }

    override fun onShow() {
        if (usbOpen) usb.onShow()
        // Маршрут іде, а людина повернулася на «Медіа» — одразу екран маршруту.
        if (!routesOpen && !usbOpen && content != CenterContent.CompanionStream && rt.routes.status.active) {
            routesOpen = true
            routes.view.visibility = View.VISIBLE
            render()
        }
        if (routesOpen) routes.onShow()
        if (content == CenterContent.CompanionStream) view.post { renderCompanion() }
    }

    private fun openCompanion() {
        if (routesOpen) closeRoutes()
        content = CenterContent.CompanionStream
        val p = rt.prefs
        val host = p.getString(ConsoleRuntime.KEY_COMPANION_HOST, null)?.takeIf { it.isNotBlank() } ?: ConsoleRuntime.DEFAULT_COMPANION_HOST
        val token = p.getString(ConsoleRuntime.KEY_COMPANION_TOKEN, "").orEmpty()
        val route = if (p.getBoolean(ConsoleRuntime.KEY_COMPANION_BT, false)) AudioRoute.COMPANION_BT else AudioRoute.CONSOLE
        val c = client ?: CompanionClient(a) { state, denied ->
            companion = state
            overlayDenied = denied
            renderCompanion()
        }.also { client = it }
        c.connect(CompanionConfig(host = host, token = token, audioRoute = route))
        render()
    }

    fun closeCompanion() {
        content = CenterContent.Media
        shownBounds = null
        client?.disconnect()
        client = null
        companion = null
        render()
    }

    private fun renderCompanion() {
        val s = companion
        val link = when (s?.link) {
            LinkState.CONNECTING -> CompanionLink.CONNECTING
            LinkState.CONNECTED -> CompanionLink.CONNECTED
            LinkState.STALE -> CompanionLink.STALE
            LinkState.LOST -> CompanionLink.LOST
            null -> null
        }
        val ui = CompanionLogic.state(rt.features.companionEnabled, hostConfigured = true, link = link ?: CompanionLink.CONNECTING, hasVideo = (s?.videoWidth ?: 0) > 0)
        val bt = s?.desiredAudioRoute == AudioRoute.COMPANION_BT
        audioChip.text = when {
            s != null && s.audioRoute != s.desiredAudioRoute && s.link == LinkState.CONNECTED -> "Перемикаємо…"
            bt -> "Звук: BT компаньйона"
            else -> "Звук: консоль"
        }
        streamMessage.visibility = if (ui == CompanionUi.STREAMING && !overlayDenied) View.GONE else View.VISIBLE
        when {
            overlayDenied -> message("Немає дозволу показувати стрім", "Провізіонування: appops set ${a.packageName} SYSTEM_ALERT_WINDOW allow", "Шукати знову")
            ui == CompanionUi.NOT_CONNECTED -> message(
                "Компаньйон не під'єднано",
                "1. Кабель USB-Ethernet між консоллю і Raspberry Pi.\n2. Живлення Pi — запуск до хвилини.\n3. Консоль знайде його сама.",
                "Шукати знову",
            )
            ui == CompanionUi.CONNECTING -> message("З'єднуємося з компаньйоном…", "Зазвичай 10–30 секунд", "Скасувати")
            ui == CompanionUi.NO_SIGNAL -> message(
                "Немає сигналу від компаньйона",
                "Зв'язок є, але відео не надходить. Пробуємо перезапустити стрім… Тренування й керування працюють як завжди.",
                "Перезапустити стрім",
            )
            else -> Unit
        }
        val c = client ?: return
        // Вікно стріму — окреме системне вікно поверх консолі: будь-який шар стану доріжки
        // (відлік, гальмування, підсумок, «Ключ вийнято», «Немає зв'язку») його ховає.
        if (StreamVisibility.show(ui, shell.isLayerShown(), overlayDenied, view.isShown && streamBox.width > 0)) {
            val loc = IntArray(2)
            streamBox.getLocationOnScreen(loc)
            val bounds = intArrayOf(loc[0], loc[1], streamBox.width, streamBox.height)
            if (StreamVisibility.boundsChanged(shownBounds, bounds)) {
                shownBounds = bounds
                c.show(bounds[0], bounds[1], bounds[2], bounds[3])
            }
        } else if (shownBounds != null) {
            shownBounds = null
            c.hide()
        }
    }

    private fun message(title: String, text: String, action: String) {
        streamTitle.text = title
        streamText.text = text
        streamAction.text = action
    }

    private fun streamActionClicked() {
        when (streamAction.text.toString()) {
            "Скасувати" -> closeCompanion()
            else -> openCompanion() // «Шукати знову» / «Перезапустити стрім» — новий connect
        }
    }

    private fun toggleAudio() {
        val bt = !rt.prefs.getBoolean(ConsoleRuntime.KEY_COMPANION_BT, false)
        rt.prefs.edit().putBoolean(ConsoleRuntime.KEY_COMPANION_BT, bt).apply()
        client?.setAudioRoute(if (bt) AudioRoute.COMPANION_BT else AudioRoute.CONSOLE)
        renderCompanion()
    }

}
