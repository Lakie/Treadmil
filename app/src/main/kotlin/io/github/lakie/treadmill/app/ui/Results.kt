package io.github.lakie.treadmill.app.ui

import android.content.Context
import android.view.Gravity
import android.widget.Toast
import io.github.lakie.treadmill.api.TreadmillApi

/** Людські тексти відмов сервісу (показуємо лише відмови, «прийнято» — мовчки). */
object Results {
    private val TEXT = mapOf(
        TreadmillApi.RESULT_NO_LINK to "Немає зв'язку з доріжкою",
        TreadmillApi.RESULT_NOT_IDLE to "Полотно ще рухається",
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
    )

    fun text(code: Int): String = if (code == TreadmillApi.RESULT_OK) "Прийнято" else TEXT[code] ?: "Код $code"

    /** Показати відмову коротким повідомленням; OK — нічого. */
    fun toast(context: Context, code: Int) {
        if (code == TreadmillApi.RESULT_OK) return
        // Угорі, а не внизу по центру: не накриває нижню смугу з кнопкою «Стоп».
        Toast.makeText(context, text(code), Toast.LENGTH_SHORT).apply {
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, (120 * context.resources.displayMetrics.density).toInt())
        }.show()
    }
}
