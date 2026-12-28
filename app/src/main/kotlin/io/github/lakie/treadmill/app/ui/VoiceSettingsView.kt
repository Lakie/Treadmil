package io.github.lakie.treadmill.app.ui

import android.app.Activity
import android.content.Intent
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.console.voice.VoiceCategory
import io.github.lakie.treadmill.console.voice.VoiceLanguage
import io.github.lakie.treadmill.console.voice.VoiceSettings

/**
 * «Налаштування › Голосовий тренер» (`docs/dev/voice-coach.md`): тихий режим, які події
 * озвучувати, мова, гучність, вільне тренування. У кожного профілю свої. Доступно й під час
 * руху: голос нічого не надсилає доріжці.
 */
class VoiceSettingsView(
    private val a: Activity,
    private val rt: ConsoleRuntime,
    private val content: LinearLayout,
    private val reopen: () -> Unit,
) {
    /** Блок, що лишається доступним під час руху. */
    val root: LinearLayout = a.vertical()
    private var status: TextView? = null

    fun build() {
        content.addView(root, lp(MATCH, WRAP))
        val profile = rt.profile()
        val s = rt.voice.settings(profile.id)
        fun save(n: VoiceSettings) {
            rt.voice.save(profile.id, n)
            reopen()
        }
        text("Профіль: ${profile.name}" + if (profile.isGuest) " (до перезапуску консолі)" else "", Palette.TEXT_2, 24)
        switch("Тихий режим — нічого не озвучувати", s.quiet) { save(s.copy(quiet = it)) }

        header("Що озвучувати")
        for (c in VoiceCategory.entries) {
            switch(c.uk, c in s.categories) { on -> save(s.copy(categories = if (on) s.categories + c else s.categories - c)) }
        }
        if (VoiceCategory.FREE_RUN in s.categories) {
            text("Вільне тренування: кожен кілометр і ще —", Palette.TEXT_3, 22)
            val row = a.horizontal()
            for (m in listOf(0, 5, 10, 15)) {
                row.addView(
                    a.button(if (m == 0) "лише км" else "кожні $m хв", 22, if (s.freeEveryMinutes == m) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 16) {
                        save(s.copy(freeEveryMinutes = m))
                    },
                    lp(WRAP, a.dp(64)).apply { rightMargin = a.dp(8) },
                )
            }
            root.addView(row, lp(WRAP, WRAP).apply { bottomMargin = a.dp(16) })
        }

        header("Мова й гучність")
        val langs = a.horizontal()
        for (l in VoiceLanguage.entries) {
            langs.addView(
                a.button(l.uk, 22, if (s.language == l) Palette.SURFACE_3 else Palette.SURFACE_2, radiusDp = 16) { save(s.copy(language = l)) },
                lp(WRAP, a.dp(64)).apply { rightMargin = a.dp(8) },
            )
        }
        root.addView(langs, lp(WRAP, WRAP).apply { bottomMargin = a.dp(12) })
        status = a.label(rt.voice.engineStatus, 22, Palette.TEXT_3).also { root.addView(it, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) }) }
        val vol = a.horizontal()
        vol.addView(a.label("Гучність фраз", 24, Palette.TEXT_2), lp(0, WRAP, 1f))
        vol.addView(a.button("−", 32, Palette.SURFACE_3) { save(s.copy(volume = (s.volume - 10).coerceAtLeast(10))) }, lp(a.dp(80), a.dp(72)))
        vol.addView(a.label("${s.volume} %", 28, Palette.TEXT, bold = true).apply { gravity = android.view.Gravity.CENTER }, lp(a.dp(140), WRAP))
        vol.addView(a.button("+", 32, Palette.SURFACE_3) { save(s.copy(volume = (s.volume + 10).coerceAtMost(100))) }, lp(a.dp(80), a.dp(72)))
        root.addView(vol, lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
        text("Голос іде туди ж, куди музика (динаміки чи Bluetooth), і від тієї ж системної гучності. На час фрази музика приглушується.", Palette.TEXT_3, 22)
        val actions = a.horizontal()
        actions.addView(a.button("Прослухати", 24) { rt.voice.preview(profile.id); status?.text = rt.voice.engineStatus }, lp(WRAP, a.dp(72)))
        actions.space(a.dp(16))
        actions.addView(
            a.button("Голоси Android (синтез мови)", 24) {
                runCatching { a.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            },
            lp(WRAP, a.dp(72)),
        )
        root.addView(actions, lp(WRAP, WRAP).apply { bottomMargin = a.dp(16) })
        text("Української немає в списку — встановіть український голос у синтезі мови Android; до того звучить англійська або сигнали.", Palette.TEXT_3, 22)
    }

    fun refresh() {
        status?.text = rt.voice.engineStatus
    }

    private fun header(t: String) {
        root.addView(a.label(t, 28, Palette.TEXT, bold = true), lp(WRAP, WRAP).apply { topMargin = a.dp(16); bottomMargin = a.dp(12) })
    }

    private fun text(t: String, color: Int, size: Int) {
        root.addView(a.label(t, size, color), lp(MATCH, WRAP).apply { bottomMargin = a.dp(12) })
    }

    private fun switch(t: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        root.addView(Switch(a).apply {
            text = t
            textSize = 24f
            setTextColor(Palette.TEXT)
            isChecked = checked
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }, lp(MATCH, a.dp(64)).apply { bottomMargin = a.dp(8) })
    }
}
