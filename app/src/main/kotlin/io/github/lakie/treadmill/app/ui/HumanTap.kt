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
        /**
         * Обробник натискання, що отримує [HumanTap].
         *
         * [filterObscured] — відкидати дотики, коли кнопку накриває чуже вікно (захист від
         * tapjacking). Для STOP **завжди false** (типово): на API 23 навіть Toast над кнопкою
         * змушує систему відкинути дотик, і STOP мовчки пропав би — фільтр, що може з'їсти
         * STOP, небезпечний. `true` — лише для дій, що запускають рух чи дають дозвіл.
         */
        fun View.onHumanTap(filterObscured: Boolean = false, block: (HumanTap) -> Unit) {
            filterTouchesWhenObscured = filterObscured
            isClickable = true
            setOnClickListener { block(HumanTap()) }
        }
    }
}
