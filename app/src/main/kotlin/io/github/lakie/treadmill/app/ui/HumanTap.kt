package io.github.lakie.treadmill.app.ui

import android.view.View

/**
 * Доказ дотику людини (інваріант Р1). `ConsoleRuntime.stop` приймає лише [HumanTap], а його
 * конструктор приватний: екземпляр з'являється тільки в обробнику натискання кнопки, який
 * ставить [onHumanTap]. Тож STOP не можна викликати з колбеків життєвого циклу, таймерів чи
 * стану доріжки — код просто не скомпілюється без `HumanTap`.
 */
class HumanTap private constructor() {
    companion object {
        /** Обробник натискання, що отримує [HumanTap]. Дотики крізь чужі вікна поверх ігноруються. */
        fun View.onHumanTap(block: (HumanTap) -> Unit) {
            filterTouchesWhenObscured = true
            isClickable = true
            setOnClickListener { block(HumanTap()) }
        }
    }
}
