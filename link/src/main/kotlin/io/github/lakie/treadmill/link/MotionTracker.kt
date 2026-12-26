package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.KeypadEvent
import io.github.lakie.treadmill.protocol.KeypadStatus

/**
 * Виводить [Motion] з послідовності кадрів стану.
 *
 * - Подія 63 — гальмування; подія 01 — початок відліку.
 * - Відлік: b3 несе цифри 3-2-1, потім клавіатура їде на 0.3 км/год (b3 = 3). Тому відлік
 *   закінчується, коли після цифри 1 b3 змінюється, або пішов таймер/дистанція.
 * - Якщо приєдналися посеред відліку (кадр 01 не бачили): b3 у 1..3 при нульових таймері й
 *   дистанції вважаємо відліком (на 0.3 км/год у першу секунду це помилка менш ніж на 1 с).
 * - b3 = 0 — спокій.
 */
internal class MotionTracker {
    var motion: Motion = Motion.UNKNOWN
        private set
    private var countdownSawOne = false

    fun update(status: KeypadStatus): Motion {
        val speed = status.speedTenthsKmh
        motion = when {
            status.event == KeypadEvent.BRAKING -> Motion.BRAKING
            status.event == KeypadEvent.START -> {
                countdownSawOne = false
                Motion.COUNTDOWN
            }
            motion == Motion.COUNTDOWN -> countdownStep(status)
            speed == 0 -> Motion.IDLE
            motion != Motion.MOVING && motion != Motion.BRAKING && looksLikeCountdown(status) -> {
                countdownSawOne = speed == 1
                Motion.COUNTDOWN
            }
            else -> Motion.MOVING
        }
        return motion
    }

    fun onLinkLost() {
        motion = Motion.UNKNOWN
        countdownSawOne = false
    }

    private fun countdownStep(status: KeypadStatus): Motion {
        val speed = status.speedTenthsKmh
        if (speed == 0) return Motion.IDLE
        if (speed == 1) countdownSawOne = true
        val timerRunning = status.elapsedSeconds > 0 || status.distanceMeters > 0
        return if ((countdownSawOne && speed != 1) || timerRunning || speed > MAX_COUNTDOWN_DIGIT) Motion.MOVING else Motion.COUNTDOWN
    }

    private fun looksLikeCountdown(status: KeypadStatus): Boolean =
        status.speedTenthsKmh in 1..MAX_COUNTDOWN_DIGIT && status.elapsedSeconds == 0 && status.distanceMeters == 0

    private companion object {
        const val MAX_COUNTDOWN_DIGIT = 3
    }
}
