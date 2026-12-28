package io.github.lakie.treadmill.app.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lakie.treadmill.app.console.ProgramChoice
import io.github.lakie.treadmill.app.garmin.GarminActivity
import io.github.lakie.treadmill.app.ui.HumanTap.Companion.onHumanTap
import io.github.lakie.treadmill.app.garmin.GarminSync
import io.github.lakie.treadmill.app.usb.UsbVolumes
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.DefaultHome
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.Greeting
import io.github.lakie.treadmill.console.LauncherTile
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.library.HomeTiles
import java.util.Calendar

/**
 * Лаунчер (5.1): «Старт» — найбільша ціль, три швидкі старти, Програми й Історія; справа —
 * останнє тренування і сітка застосунків 3×2. Над усім — банер Garmin, поки є постійна проблема
 * вивантаження (торкнутися — сторінка Garmin того профілю).
 */
class HomePage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.horizontal(Gravity.NO_GRAVITY).apply { setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24)) }
    private val greeting = a.label("", 40, Palette.TEXT, bold = true)
    /**
     * Великий «Старт» — вільне тренування. Якщо на «Програми» вибрано програму, але не запущено,
     * спершу питаємо: почати її чи вільний старт (UX-баг 1157) — START без вибору не шлемо.
     */
    private val start = a.button("▶  Старт", 56, Palette.PRIMARY, Palette.ON_PRIMARY, radiusDp = 28) {
        if (rt.programChoice != null) ProgramChoiceDialog.show(a, rt, shell) else Results.start(a, rt) { rt.controller.start() }
    }
    private val startNote = a.label("", 24, Palette.WARN)
    /** Плитки «Ходьба / Підйом / Біг» — тренування бібліотеки ([HomeTiles]); підписи — з особистих швидкостей. */
    private val quick = ArrayList<TextView>()
    private var quickShown = ""

    /** Плитки «Флешка» (тут і в «Медіа»): тьмяні, поки носія немає (дотик однаково відкриває — там пояснення). */
    private val usbTiles = ArrayList<View>()
    private val lastWorkout = a.label("", 24, Palette.TEXT_2)
    private var garminProfile = 0L
    private val garminBanner = a.label("", 22, Palette.ON_WARN, bold = true).apply {
        background = rounded(Palette.WARN, a.dp(12))
        setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(12))
        isClickable = true
        filterTouchesWhenObscured = true
        visibility = View.GONE
        setOnClickListener { a.startActivity(GarminActivity.intent(a, garminProfile)) }
    }

    // Консоль не типовий HOME — після перезавантаження Android покаже вибір (R804, П4).
    private val homeBanner = a.label(DefaultHome.BANNER_TEXT + "  ›", 22, Palette.ON_WARN, bold = true).apply {
        background = rounded(Palette.WARN, a.dp(12))
        setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(12))
        isClickable = true
        filterTouchesWhenObscured = true
        visibility = View.GONE
        setOnClickListener { HomeSetup.open(a) }
    }
    private var homeCheckedAt = 0L

    init {
        // «Старт» тонкої панелі при вибраній програмі: консоль виходить наперед і питає тут.
        rt.askProgramChoice = { ProgramChoiceDialog.show(a, rt, shell) }
    }

    init {
        val left = a.vertical()
        left.addView(greeting)
        left.addView(homeBanner, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        left.addView(garminBanner, lp(MATCH, WRAP).apply { topMargin = a.dp(12) })
        left.space(a.dp(24))
        left.addView(start, lp(MATCH, a.dp(250)))
        left.addView(startNote, lp(MATCH, a.dp(40)).apply { topMargin = a.dp(8) })
        val q = a.horizontal(Gravity.NO_GRAVITY)
        // Дотик плитки нічого не шле: відкриває підтвердження швидкостей на «Програми»,
        // старт — окремим «▶ Підтвердити й почати» (без випадкового руху з одного дотику).
        HomeTiles.DEFAULTS.forEachIndexed { i, tile ->
            val b = a.button(tile.title, 26, Palette.SURFACE_2, radiusDp = 20) {}.apply {
                setLineSpacing(0f, 1.2f)
                onHumanTap(filterObscured = true) { openTile(tile) }
            }
            quick += b
            q.addView(b, lp(0, a.dp(140), 1f).apply { if (i > 0) leftMargin = a.dp(16) })
        }
        left.addView(q, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        val more = a.horizontal(Gravity.NO_GRAVITY)
        more.addView(a.button("Програми", 26, Palette.SURFACE_2, radiusDp = 20) { shell.navigate(Page.PROGRAMS) }, lp(0, a.dp(100), 1f))
        more.space(a.dp(16))
        more.addView(a.button("Історія", 26, Palette.SURFACE_2, radiusDp = 20) { shell.navigate(Page.HISTORY) }, lp(0, a.dp(100), 1f))
        left.addView(more, lp(MATCH, WRAP).apply { topMargin = a.dp(16) })
        view.addView(left, lp(0, MATCH, 3f))
        view.space(a.dp(32))

        val right = a.vertical()
        right.addView(a.label("Останнє тренування", 24, Palette.TEXT_3))
        right.addView(lastWorkout, lp(MATCH, WRAP).apply { topMargin = a.dp(8); bottomMargin = a.dp(24) })
        right.addView(a.label("Застосунки", 24, Palette.TEXT_3))
        right.addView(appGrid(Apps.tiles(a)), lp(MATCH, 0, 1f).apply { topMargin = a.dp(8) })
        view.addView(right, lp(0, MATCH, 2f))
    }

    private fun openTile(tile: HomeTiles.Tile) {
        (shell.page(Page.PROGRAMS) as? ProgramsPage)?.openConfirm(ProgramChoice.Library(tile.workout, null, null))
        shell.navigate(Page.PROGRAMS)
    }

    /** Підписи плиток: назва, тривалість, швидкості й нахил профілю з урахуванням лімітів. */
    private fun renderTiles() {
        val speeds = rt.workouts.library.settings(rt.profile().id).speeds
        val limits = rt.profiles.limits()
        val key = "$speeds|$limits"
        if (key == quickShown) return
        quickShown = key
        val lines = HomeTiles.DEFAULTS.map { HomeTiles.summary(it, speeds, limits).line }
        HomeTiles.DEFAULTS.forEachIndexed { i, tile ->
            val text = "${tile.title}\n${lines[i]}"
            val sp = android.text.SpannableString(text)
            sp.setSpan(android.text.style.AbsoluteSizeSpan(20, true), tile.title.length + 1, text.length, 0)
            sp.setSpan(android.text.style.ForegroundColorSpan(Palette.TEXT_2), tile.title.length + 1, text.length, 0)
            quick[i].text = sp
        }
    }

    private fun appGrid(tiles: List<LauncherTile>): View {
        val grid = a.vertical()
        tiles.chunked(3).forEach { row ->
            val r = a.horizontal(Gravity.NO_GRAVITY)
            row.forEachIndexed { i, t -> r.addView(appTile(t), lp(0, MATCH, 1f).apply { if (i > 0) leftMargin = a.dp(16) }) }
            repeat(3 - row.size) { r.addView(View(a), lp(0, MATCH, 1f).apply { leftMargin = a.dp(16) }) }
            grid.addView(r, lp(MATCH, 0, 1f).apply { bottomMargin = a.dp(16) })
        }
        return grid
    }

    fun appTile(t: LauncherTile): View {
        val text = if (t.note != null) "${t.label}\n${t.note}" else t.label
        val b: TextView = a.button(text, 26, Palette.SURFACE_2, radiusDp = 20) {
            when {
                t.isAllApps -> shell.navigate(Page.ALL_APPS)
                t.id == USB_TILE -> openUsb()
                else -> Apps.open(a, t)
            }
        }
        if (t.id == USB_TILE) usbTiles += b
        if (t.note != null) {
            val s = android.text.SpannableString(text)
            s.setSpan(android.text.style.ForegroundColorSpan(Palette.WARN), t.label.length + 1, text.length, 0)
            s.setSpan(android.text.style.AbsoluteSizeSpan(20, true), t.label.length + 1, text.length, 0)
            b.text = s
        }
        return b
    }

    private fun openUsb() {
        (shell.page(Page.MEDIA) as? MediaPage)?.openUsb()
        shell.navigate(Page.MEDIA)
    }

    override fun render() {
        val t = rt.telemetry
        val usbAlpha = if (UsbVolumes.volumes.isNotEmpty()) 1f else 0.4f
        usbTiles.forEach { if (it.alpha != usbAlpha) it.alpha = usbAlpha }
        greeting.text = "${Greeting.forHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))}, ${rt.profile().name}"
        val canStart = t.link == LinkStatus.CONNECTED && t.belt == Belt.IDLE
        // Вигляд «неактивна», але дотик лишається: на нього людина бачить причину (Results.start).
        start.alpha = if (canStart) 1f else 0.4f
        renderTiles()
        val banner = GarminSync.bannerText(rt.garmin.problems) { id -> rt.profiles.profiles().firstOrNull { it.id == id }?.name }
        garminBanner.visibility = if (banner == null) View.GONE else View.VISIBLE
        if (banner != null) {
            garminProfile = banner.first
            if (garminBanner.text.toString() != banner.second) garminBanner.text = banner.second
        }
        // Людина могла змінити HOME у налаштуваннях і повернутися: перевіряємо не частіше ніж раз на 5 с.
        val now = android.os.SystemClock.elapsedRealtime()
        if (homeCheckedAt == 0L || now - homeCheckedAt > HOME_CHECK_MS) checkHome(now)
        startNote.text = when {
            t.link != LinkStatus.CONNECTED -> "Немає зв'язку з доріжкою — стартуйте кнопкою ▶ на панелі"
            rt.machine.keyHint() -> "Вставте ключ безпеки"
            rt.programChoice != null -> "Вибрано «${rt.programChoice?.title}» — «Старт» запитає: почати її чи вільний старт"
            else -> ""
        }
    }

    private fun checkHome(now: Long) {
        homeCheckedAt = now
        homeBanner.visibility = if (HomeSetup.isDefault(a)) View.GONE else View.VISIBLE
    }

    override fun onShow() {
        checkHome(android.os.SystemClock.elapsedRealtime())
        val p = rt.profile()
        // Останнє збережене (найбільший id), а не найпізніше за датою: запис без часу з мережі має
        // дату 2011 року (годинник без RTC, docs/dev/clock.md) і за датою був би в кінці. Дати тут немає.
        val last = if (p.isGuest) null else rt.history.list(p.id).maxByOrNull { it.id }?.summary
        lastWorkout.text = last?.let {
            "${Format.duration(it.durationSeconds)} · ${Format.distanceKm(it.distanceMeters)} км · ${it.caloriesKcal} ккал"
        } ?: "Тут з'явиться ваше останнє тренування"
    }

    private companion object {
        const val HOME_CHECK_MS = 5_000L
        const val USB_TILE = "usb"
    }
}
