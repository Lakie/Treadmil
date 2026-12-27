package io.github.lakie.treadmill.app.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Toast
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.console.StartFeedback

/** Людські тексти відмов сервісу (показуємо лише відмови, «прийнято» — мовчки). */
object Results {
    private val TEXT = mapOf(
        TreadmillApi.RESULT_NO_LINK to "Немає зв'язку з доріжкою",
        TreadmillApi.RESULT_NOT_IDLE to "Полотно ще рухається — зачекайте кілька секунд",
        TreadmillApi.RESULT_NOT_MOVING to "Полотно стоїть",
        TreadmillApi.RESULT_KEY_REMOVED to "Ключ безпеки вийнято",
        TreadmillApi.RESULT_BUSY to "Зараз керує інша програма",
        TreadmillApi.RESULT_PAUSED to "Програма на паузі",
        TreadmillApi.RESULT_NOT_ALLOWED to "Не дозволено",
        TreadmillApi.RESULT_CLOSED to "Зв'язок закрито для оновлення",
        TreadmillApi.RESULT_NEEDS_CONSENT to "Потрібна згода",
        TreadmillApi.RESULT_INVALID_TOKEN to "Консоль ще під'єднується до доріжки",
        TreadmillApi.RESULT_NOT_SAFE to "Доріжка не в спокої",
        TreadmillApi.RESULT_UNAVAILABLE to "Сервіс доріжки недоступний",
        TreadmillApi.RESULT_NEEDS_CONSENT_LATER to "Згода — після зупинки",
        TreadmillApi.RESULT_LIMIT to "Забагато підключень",
        TreadmillApi.RESULT_PROFILE_LIMIT to "Обмежено лімітом профілю",
    )

    fun text(code: Int): String = if (code == TreadmillApi.RESULT_OK) "Прийнято" else TEXT[code] ?: "Код $code"

    /**
     * «Старт» з поясненням (R804: без ключа «Старт» мовчав): причина до команди — і START не
     * шлемо; відмова сервісу чи контролера — її текст; прийнято, але полотно за кілька секунд не
     * рушило — підказка про ключ. Людина завжди бачить, чому не поїхали.
     */
    fun start(context: Context, rt: ConsoleRuntime, command: () -> Int) {
        StartFeedback.blocker(rt.telemetry)?.let { return message(context, it) }
        val code = command()
        if (code != TreadmillApi.RESULT_OK) return toast(context, code)
        Handler(Looper.getMainLooper()).postDelayed({
            StartFeedback.noMotion(rt.telemetry)?.let { message(context, it) }
        }, StartFeedback.CHECK_AFTER_MS)
    }

    fun message(context: Context, text: String) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).apply {
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, (120 * context.resources.displayMetrics.density).toInt())
        }.show()
    }

    /** Показати відмову коротким повідомленням; OK — нічого. */
    fun toast(context: Context, code: Int) {
        if (code == TreadmillApi.RESULT_OK) return
        // Угорі, а не внизу по центру: не накриває нижню смугу з кнопкою «Стоп».
        Toast.makeText(context, text(code), Toast.LENGTH_SHORT).apply {
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, (120 * context.resources.displayMetrics.density).toInt())
        }.show()
    }
}
