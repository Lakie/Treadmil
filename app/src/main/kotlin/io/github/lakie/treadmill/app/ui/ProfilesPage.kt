package io.github.lakie.treadmill.app.ui

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Toast
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.Format
import io.github.lakie.treadmill.console.Page
import io.github.lakie.treadmill.console.Profile

/**
 * «Хто тренується?» (5.12): великі картки профілів, «Гість» (без історії), «Додати». Вибір —
 * назад туди, звідки прийшли (на тренування, якщо полотно рухається). Редагування — ім'я, колір,
 * вага, вік, макс. пульс і особисті ліміти швидкості й нахилу (діють у сервісі, Р3a).
 * PIN — поле схеми без UI (рішення замовника).
 */
class ProfilesPage(shell: Shell) : PageView(shell) {
    private val a = activity
    // Фокус за замовчуванням — на контейнер, а не в поле прихованої форми (інакше Gboard
    // відкривався сам на «Хто тренується?»).
    override val view = FrameLayout(a).apply {
        isFocusableInTouchMode = true
        descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
    }
    private val cards = a.horizontal(Gravity.CENTER_VERTICAL)
    private val form = a.vertical().apply { setPadding(a.dp(48), a.dp(24), a.dp(48), a.dp(24)) }
    private val name = field("Ім'я", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
    private val age = field("Вік", InputType.TYPE_CLASS_NUMBER)
    private val weight = field("Вага, кг", InputType.TYPE_CLASS_NUMBER)
    private val maxHr = field("Макс. пульс (порожньо — 208 − 0,7 × вік)", InputType.TYPE_CLASS_NUMBER)
    private val maxSpeed = field("Ліміт швидкості, км/год (порожньо — без обмеження)", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
    private val maxIncline = field("Ліміт нахилу, % (порожньо — без обмеження)", InputType.TYPE_CLASS_NUMBER)
    private val fields get() = listOf(name, age, weight, maxHr, maxSpeed, maxIncline)
    private val colors = a.horizontal()
    private val deleteButton = a.button("Видалити профіль", 24, Palette.DANGER_BG, Palette.DANGER) { confirmDelete() }
    private var editing: Profile? = null
    private var color = 0

    init {
        val list = a.vertical(Gravity.CENTER).apply { setPadding(a.dp(32), a.dp(24), a.dp(32), a.dp(24)) }
        list.addView(a.label("Хто тренується?", 48, Palette.TEXT, bold = true))
        val scroll = HorizontalScrollView(a)
        scroll.addView(cards)
        list.addView(scroll, lp(WRAP, a.dp(380)).apply { topMargin = a.dp(32) })
        view.addView(list, flp(MATCH, MATCH))

        form.addView(a.label("Профіль", 40, Palette.TEXT, bold = true))
        val cols = a.horizontal(Gravity.TOP)
        val c1 = a.vertical()
        val c2 = a.vertical()
        listOf(name, age, weight).forEach { c1.addView(it.first, lp(MATCH, WRAP).apply { topMargin = a.dp(16) }) }
        listOf(maxHr, maxSpeed, maxIncline).forEach { c2.addView(it.first, lp(MATCH, WRAP).apply { topMargin = a.dp(16) }) }
        cols.addView(c1, lp(0, WRAP, 1f))
        cols.space(a.dp(48))
        cols.addView(c2, lp(0, WRAP, 1f))
        form.addView(cols)
        form.addView(a.label("Колір", 22, Palette.TEXT_2), lp(WRAP, WRAP).apply { topMargin = a.dp(24) })
        form.addView(colors, lp(WRAP, a.dp(72)).apply { topMargin = a.dp(8) })
        form.fill()
        val actions = a.horizontal()
        actions.addView(deleteButton, lp(WRAP, a.dp(80)))
        actions.fill()
        actions.addView(a.button("Скасувати", 26) { showForm(false) }, lp(WRAP, a.dp(80)).apply { rightMargin = a.dp(16) })
        actions.addView(a.button("Зберегти", 28, Palette.PRIMARY, Palette.ON_PRIMARY) { save() }, lp(a.dp(280), a.dp(80)))
        form.addView(actions)
        form.setBackgroundColor(Palette.BG)
        view.addView(form, flp(MATCH, MATCH))
        showForm(false)
    }

    private fun field(hint: String, type: Int): Pair<View, EditText> {
        val box = a.vertical()
        box.addView(a.label(hint, 22, Palette.TEXT_2))
        val e = Keyboard.field(a, type).apply {
            textSize = 28f
            setTextColor(Palette.TEXT)
            background = rounded(Palette.SURFACE_2, a.dp(12))
            setPadding(a.dp(16), 0, a.dp(16), 0)
            minHeight = a.dp(72)
        }
        box.addView(e, lp(MATCH, a.dp(72)).apply { topMargin = a.dp(8) })
        return box to e
    }

    override fun onHide() {
        Keyboard.hide(a)
    }

    override fun onShow() {
        showForm(false)
        cards.removeAllViews()
        val current = rt.profile()
        (rt.profiles.profiles() + Profile.GUEST).forEach { cards.addView(card(it, it.id == current.id), lp(a.dp(300), a.dp(340)).apply { rightMargin = a.dp(24) }) }
        cards.addView(
            a.button("+\nДодати", 32, Palette.SURFACE, Palette.TEXT_2, radiusDp = 28, stroke = Palette.LINE, dashed = true) { edit(null) },
            lp(a.dp(300), a.dp(340)),
        )
    }

    private fun card(p: Profile, selected: Boolean): View {
        val col = a.vertical(Gravity.CENTER).apply {
            background = rounded(Palette.SURFACE, a.dp(28), if (selected) Palette.SPEED else Palette.LINE, a.dp(if (selected) 4 else 2))
            isClickable = true
            filterTouchesWhenObscured = true
            setOnClickListener { choose(p) }
        }
        col.addView(View(a).apply { background = Avatar(a, p, 120) }, lp(a.dp(120), a.dp(120)))
        col.addView(a.label(p.name, 32, Palette.TEXT, bold = true).apply { gravity = Gravity.CENTER }, lp(WRAP, WRAP).apply { topMargin = a.dp(16) })
        val last = if (p.isGuest) "без історії" else rt.history.list(p.id).firstOrNull()?.summary?.let {
            "${Format.duration(it.durationSeconds)} · ${Format.distanceKm(it.distanceMeters)} км"
        } ?: "ще без тренувань"
        col.addView(a.label(last, 22, Palette.TEXT_3).apply { gravity = Gravity.CENTER }, lp(WRAP, WRAP).apply { topMargin = a.dp(8) })
        if (!p.isGuest) col.addView(a.button("Змінити", 22, Palette.SURFACE_2) { edit(p) }, lp(WRAP, a.dp(64)).apply { topMargin = a.dp(12) })
        return col
    }

    private fun choose(p: Profile) {
        rt.selectProfile(p.id)
        val moving = rt.telemetry.belt != Belt.IDLE && rt.telemetry.belt != Belt.UNKNOWN
        shell.navigate(if (moving) Page.WORKOUT else Page.HOME)
    }

    private fun edit(p: Profile?) {
        editing = p
        name.second.setText(p?.name.orEmpty())
        age.second.setText(p?.age?.toString().orEmpty())
        weight.second.setText(p?.weightKg?.toString().orEmpty())
        maxHr.second.setText(p?.maxHeartRateOverride?.toString().orEmpty())
        maxSpeed.second.setText(p?.maxSpeedTenthsKmh?.let { Format.speed(it) }.orEmpty())
        maxIncline.second.setText(p?.maxInclinePercent?.toString().orEmpty())
        color = p?.colorIndex ?: rt.profiles.profiles().size % Palette.PROFILE.size
        renderColors()
        deleteButton.visibility = if (p != null) View.VISIBLE else View.INVISIBLE
        showForm(true)
    }

    private fun renderColors() {
        colors.removeAllViews()
        Palette.PROFILE.forEachIndexed { i, c ->
            colors.addView(View(a).apply {
                background = rounded(c, a.dp(32), if (i == color) Palette.TEXT else null, a.dp(4))
                isClickable = true
                setOnClickListener {
                    color = i
                    renderColors()
                }
            }, LinearLayout.LayoutParams(a.dp(64), a.dp(64)).apply { rightMargin = a.dp(16) })
        }
    }

    private fun showForm(show: Boolean) {
        // Форма закривається («Зберегти», «Скасувати») — клавіатура разом з нею.
        if (!show) Keyboard.hide(a)
        // Поля прихованої форми фокусу не беруть; фокус у поле — лише дотиком людини у видимій формі.
        for (f in fields) {
            f.second.isFocusable = show
            f.second.isFocusableInTouchMode = show
            if (!show) f.second.clearFocus()
        }
        form.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) view.requestFocus()
    }

    private fun save() {
        val n = name.second.text.toString().trim()
        if (n.isEmpty()) {
            Toast.makeText(a, "Вкажіть ім'я", Toast.LENGTH_SHORT).show()
            return
        }
        fun int(e: EditText) = e.text.toString().trim().toIntOrNull()
        val speed = maxSpeed.second.text.toString().trim().replace(',', '.').toDoubleOrNull()?.let { (it * 10).toInt() }
        val p = Profile(
            id = editing?.id ?: 0,
            name = n,
            colorIndex = color,
            weightKg = int(weight.second)?.takeIf { it in 20..300 },
            age = int(age.second)?.takeIf { it in 5..110 },
            maxHeartRateOverride = int(maxHr.second)?.takeIf { it in 100..240 },
            maxSpeedTenthsKmh = speed?.takeIf { it in 10..220 },
            maxInclinePercent = int(maxIncline.second)?.takeIf { it in 0..15 },
            pin = editing?.pin,
        )
        val id = rt.saveProfile(p)
        if (editing == null) rt.selectProfile(id)
        onShow()
    }

    private fun confirmDelete() {
        val p = editing ?: return
        AlertDialog.Builder(a)
            .setMessage("Видалити профіль «${p.name}» разом з його історією? Дію не можна скасувати.")
            .setPositiveButton("Видалити") { _, _ ->
                rt.deleteProfile(p.id)
                onShow()
            }
            .setNegativeButton("Залишити", null)
            .show()
    }
}
