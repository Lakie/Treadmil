package io.github.lakie.treadmill.protocol

/**
 * Межі значень команд — єдине місце, де вони обрізаються (ADR 0001, Р3).
 * Ліміти профілю (Р3a) мають бути вужчими і застосовуються арбітром поверх цих.
 */
public data class TreadmillLimits(
    val minSpeedTenthsKmh: Int,
    val maxSpeedTenthsKmh: Int,
    val minInclinePercent: Int,
    val maxInclinePercent: Int,
) {
    init {
        require(minSpeedTenthsKmh in 1..maxSpeedTenthsKmh) { "некоректний діапазон швидкості $minSpeedTenthsKmh..$maxSpeedTenthsKmh" }
        require(maxSpeedTenthsKmh <= 0xFFFF) { "maxSpeedTenthsKmh $maxSpeedTenthsKmh не вміщається в кадр" }
        require(minInclinePercent in 0..maxInclinePercent) { "некоректний діапазон нахилу $minInclinePercent..$maxInclinePercent" }
        require(maxInclinePercent <= 0xFF) { "maxInclinePercent $maxInclinePercent не вміщається в кадр" }
    }

    public fun clampSpeed(speedTenthsKmh: Int): Int = speedTenthsKmh.coerceIn(minSpeedTenthsKmh, maxSpeedTenthsKmh)

    public fun clampIncline(inclinePercent: Int): Int = inclinePercent.coerceIn(minInclinePercent, maxInclinePercent)

    /** Вужчі межі (наприклад, профілю) не можуть вийти за ці. */
    public fun narrowedBy(other: TreadmillLimits): TreadmillLimits = TreadmillLimits(
        minSpeedTenthsKmh = clampSpeed(other.minSpeedTenthsKmh),
        maxSpeedTenthsKmh = clampSpeed(other.maxSpeedTenthsKmh),
        minInclinePercent = clampIncline(other.minInclinePercent),
        maxInclinePercent = clampIncline(other.maxInclinePercent),
    )

    public companion object {
        /**
         * Дефолтні межі штатного застосунку Bodi: 1.0–22.0 км/год, нахил 0–15 %.
         * Фактичні межі нашої доріжки ще не виміряні — арбітр має застосовувати ліміти профілю.
         */
        public val DEFAULT: TreadmillLimits = TreadmillLimits(
            minSpeedTenthsKmh = 10,
            maxSpeedTenthsKmh = 220,
            minInclinePercent = 0,
            maxInclinePercent = 15,
        )
    }
}

/** Фабрика кадрів команд з обрізанням значень за [TreadmillLimits]. */
public object Commands {
    /**
     * Порожній кадр (`CMD = 0`) — тримає лінк, клавіатура на нього не реагує. Штатний
     * застосунок у ньому повторює поточну задану швидкість і нахил; 0 — «не задано».
     * Ненульові значення обрізаються за [limits], як і в командах.
     */
    public fun idle(
        speedTenthsKmh: Int = 0,
        inclinePercent: Int = 0,
        limits: TreadmillLimits = TreadmillLimits.DEFAULT,
    ): CommandFrame = CommandFrame(
        if (speedTenthsKmh <= 0) 0 else limits.clampSpeed(speedTenthsKmh),
        if (inclinePercent <= 0) 0 else limits.clampIncline(inclinePercent),
        CommandCode.NONE,
    )

    public fun stop(): CommandFrame = CommandFrame(0, 0, CommandCode.STOP)

    /** START; клавіатура ігнорує швидкість у кадрі й стартує з 0.3 км/год після відліку. */
    public fun start(speedTenthsKmh: Int, limits: TreadmillLimits = TreadmillLimits.DEFAULT): CommandFrame =
        CommandFrame(limits.clampSpeed(speedTenthsKmh), 0, CommandCode.START)

    public fun setSpeed(
        speedTenthsKmh: Int,
        inclinePercent: Int,
        limits: TreadmillLimits = TreadmillLimits.DEFAULT,
    ): CommandFrame = CommandFrame(limits.clampSpeed(speedTenthsKmh), limits.clampIncline(inclinePercent), CommandCode.SET_SPEED)

    public fun setIncline(
        speedTenthsKmh: Int,
        inclinePercent: Int,
        limits: TreadmillLimits = TreadmillLimits.DEFAULT,
    ): CommandFrame = CommandFrame(limits.clampSpeed(speedTenthsKmh), limits.clampIncline(inclinePercent), CommandCode.SET_INCLINE)
}
