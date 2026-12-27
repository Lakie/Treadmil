package io.github.lakie.treadmill.updater

/**
 * Що побачив зонд порту доріжки за час проби (ADR 0001, Р7.4).
 * @property opened порт відкрився;
 * @property readError під час читання була помилка;
 * @property bytesRead скільки байтів прочитано (будь-яких, не лише валідних кадрів);
 * @property safeIdle лінк за валідними кадрами каже «спокій ≥ 3 с» (`LinkSnapshot.safeForUpdate`).
 */
public data class PortProbe(
    val opened: Boolean,
    val readError: Boolean = false,
    val bytesRead: Long = 0,
    val safeIdle: Boolean = false,
)

/**
 * Класифікація проби в [TreadmillGate]. NO_FRAMES на каналі dev означає автовстановлення, тому
 * він можливий **лише** коли порт відкрився, читався без помилок і за весь час не прийшло жодного
 * байта (планшет на столі). Будь-яка невизначеність — не відкрився (EACCES/EBUSY), JNI недоступний,
 * помилка читання, байти є, але кадрів не розібрано (наприклад, порт ділиться з іншим читачем), —
 * це BUSY.
 */
public object GateClassifier {
    public fun classify(probe: PortProbe): TreadmillGate = when {
        !probe.opened || probe.readError -> TreadmillGate.BUSY
        probe.bytesRead == 0L -> TreadmillGate.NO_FRAMES
        probe.safeIdle -> TreadmillGate.SAFE_IDLE
        else -> TreadmillGate.BUSY
    }
}
