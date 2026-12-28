package io.github.lakie.treadmill.app.voice

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Приглушення власних плеєрів консолі (музика й відео з флешки) на час фрази голосового тренера.
 *
 * Сторонні застосунки (YouTube, відеоплеєри) приглушуються через `AudioFocus`
 * `GAIN_TRANSIENT_MAY_DUCK`. Наш `MediaPlayer` аудіофокус не слухає, тож на Android 6 сам не
 * приглушиться — плеєри консолі підписуються тут. Лише з головного потоку.
 */
object AudioDuck {
    /** Гучність плеєра консолі під час фрази (частка від звичайної). */
    const val DUCKED_VOLUME = 0.25f

    var ducked: Boolean = false
        private set

    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    /** Поточна гучність для плеєра: 1 або [DUCKED_VOLUME]. */
    val volume: Float get() = if (ducked) DUCKED_VOLUME else 1f

    fun addListener(l: (Boolean) -> Unit) {
        listeners += l
    }

    fun removeListener(l: (Boolean) -> Unit) {
        listeners -= l
    }

    internal fun set(on: Boolean) {
        if (on == ducked) return
        ducked = on
        listeners.forEach { runCatching { it(on) } }
    }
}
