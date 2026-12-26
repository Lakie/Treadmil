package io.github.lakie.treadmill.protocol

/**
 * Код команди (байт 5 кадру планшет → клавіатура, `CMD_*` штатного застосунку).
 * На нашій доріжці перевірено: [NONE], [START], [STOP], [SET_SPEED], [SET_INCLINE]
 * (docs/protocol/bodi-apk-analysis.md). Решта — з розбору APK, не перевірена.
 */
public enum class CommandCode(public val code: Int) {
    NONE(0),

    /** Старт: клавіатура веде відлік 3-2-1 і їде на 0.3 км/год; швидкість у кадрі ігнорує. */
    START(1),
    STOP(2),
    PAUSE(3),
    LOCK_SPEED_KEYS(12),
    LOCK_INCLINE_KEYS(14),
    LOCK_START_PAUSE_KEYS(16),

    /** Задати швидкість (байти 2–3). */
    SET_SPEED(21),

    /** Задати нахил (байт 4) разом зі швидкістю. */
    SET_INCLINE(22),
    FAN_OFF(50),
    FAN_LEVEL_1(51),
    FAN_LEVEL_2(52),
    FAN_LEVEL_3(53),
    FAN_LEVEL_4(54),
    FAN_LEVEL_5(55),
    FAN_LEVEL_6(56),
    ENTER_HRC(100),
    CARD_VALID(101),
    CARD_INVALID(102),
    ;

    public companion object {
        public fun fromCode(code: Int): CommandCode? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Кадр планшет → клавіатура, 12 байтів:
 * `A5 A8 SPD_H SPD_L INCL CMD MIN SEC DIST_H DIST_L HR XOR`.
 *
 * Конструктор перевіряє лише, що значення вміщаються в поля кадру. Обмеження безпеки
 * (мін/макс швидкість і нахил) — в [TreadmillLimits]; кадри з ними будує [Commands].
 */
public data class CommandFrame(
    /** Задана швидкість, 0.1 км/год. */
    val speedTenthsKmh: Int,
    val inclinePercent: Int,
    /** Сирий код команди; відомі коди — [CommandCode]. */
    val commandCode: Int,
    val minutes: Int = 0,
    val seconds: Int = 0,
    /** Поле дистанції (байти 8–9) як є; одиниці в штатному застосунку — «×100», не перевірено. */
    val distanceField: Int = 0,
    /** Пульс для режиму HRC. */
    val heartRateBpm: Int = 0,
    val type: Int = Protocol.COMMAND_TYPE_STATUS1,
) {
    public constructor(
        speedTenthsKmh: Int,
        inclinePercent: Int,
        command: CommandCode,
    ) : this(speedTenthsKmh, inclinePercent, command.code)

    init {
        requireField("speedTenthsKmh", speedTenthsKmh, U16_MAX)
        requireField("inclinePercent", inclinePercent, U8_MAX)
        requireField("commandCode", commandCode, U8_MAX)
        requireField("minutes", minutes, U8_MAX)
        requireField("seconds", seconds, U8_MAX)
        requireField("distanceField", distanceField, U16_MAX)
        requireField("heartRateBpm", heartRateBpm, U8_MAX)
        require(type == Protocol.COMMAND_TYPE_STATUS1 || type == Protocol.COMMAND_TYPE_STATUS2) {
            "type 0x%02X: очікується A8 або AA".format(type)
        }
    }

    val command: CommandCode? get() = CommandCode.fromCode(commandCode)

    public fun encode(): ByteArray {
        val f = ByteArray(Protocol.COMMAND_FRAME_LENGTH)
        f[0] = Protocol.HEADER.toByte()
        f[1] = type.toByte()
        f[2] = (speedTenthsKmh shr 8).toByte()
        f[3] = speedTenthsKmh.toByte()
        f[4] = inclinePercent.toByte()
        f[5] = commandCode.toByte()
        f[6] = minutes.toByte()
        f[7] = seconds.toByte()
        f[8] = (distanceField shr 8).toByte()
        f[9] = distanceField.toByte()
        f[10] = heartRateBpm.toByte()
        f[11] = Protocol.xor(f, 0, Protocol.COMMAND_FRAME_LENGTH - 1).toByte()
        return f
    }

    public companion object {
        private const val U8_MAX = 0xFF
        private const val U16_MAX = 0xFFFF

        private fun requireField(name: String, value: Int, max: Int) {
            require(value in 0..max) { "$name = $value поза 0..$max" }
        }

        public fun isValidFrame(frame: ByteArray): Boolean =
            frame.size == Protocol.COMMAND_FRAME_LENGTH &&
                frame.u8(0) == Protocol.HEADER &&
                (frame.u8(1) == Protocol.COMMAND_TYPE_STATUS1 || frame.u8(1) == Protocol.COMMAND_TYPE_STATUS2) &&
                Protocol.hasValidChecksum(frame)

        public fun decode(frame: ByteArray): CommandFrame? {
            if (!isValidFrame(frame)) return null
            return CommandFrame(
                speedTenthsKmh = frame.u16be(2),
                inclinePercent = frame.u8(4),
                commandCode = frame.u8(5),
                minutes = frame.u8(6),
                seconds = frame.u8(7),
                distanceField = frame.u16be(8),
                heartRateBpm = frame.u8(10),
                type = frame.u8(1),
            )
        }
    }
}
