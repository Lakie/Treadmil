package io.github.lakie.treadmill.protocol

/**
 * Код події/режиму в байті b5 кадру стану (`KEYCODE_*` штатного застосунку).
 * На нашій клавіатурі підтверджено лише [NONE], [START], [STOP], [QUICK_STOP], [BRAKING];
 * решта — з розбору APK Bodi і на R804 не спостерігалась.
 */
public enum class KeypadEvent(public val codes: IntRange) {
    NONE(0..0),
    START(1..1),
    STOP(2..2),
    PAUSE(3..3),
    COOL_DOWN(4..4),

    /** Ключ безпеки вийнято. */
    QUICK_STOP(5..5),
    SPEED_UP(6..6),
    SPEED_DOWN(7..7),
    INCLINE_UP(8..8),
    INCLINE_DOWN(9..9),
    SPEED_PRESET(10..16),
    INCLINE_PRESET(17..22),
    USER_PRESENT(35..35),
    USER_ABSENT(36..36),

    /** Гальмування після стопу (`0x63`): швидкість спадає на 0.1 км/год за кадр. */
    BRAKING(0x63..0x63),
    UNKNOWN(-1..-1),
    ;

    public companion object {
        public fun fromCode(code: Int): KeypadEvent =
            entries.firstOrNull { it != UNKNOWN && code in it.codes } ?: UNKNOWN
    }
}

/**
 * Розібраний кадр клавіатура → планшет (16 байтів, `b0 = A5`, `b15 = XOR b0…b14`).
 * Значення — як їх шле клавіатура, без інтерпретації стану руху: наприклад, під час
 * відліку старту b3 несе цифри 3-2-1, а не швидкість. Похідний стан `motion` — справа `:link`.
 */
public class KeypadStatus private constructor(private val raw: ByteArray) {

    /** Задана швидкість, 0.1 км/год (b2 — старший байт, b3 — молодший). */
    public val speedTenthsKmh: Int get() = raw.u16be(2)

    /** Заданий нахил, % (ціле). */
    public val inclinePercent: Int get() = raw.u8(4)

    /** Сирий код події/режиму (b5). */
    public val eventCode: Int get() = raw.u8(5)

    public val event: KeypadEvent get() = KeypadEvent.fromCode(eventCode)

    /** Калорії, ккал (b6 — старший байт, b7 — молодший); скидаються в 0 після стопу. */
    public val caloriesKcal: Int get() = raw.u16be(6)

    /** Пульс, уд/хв; 0 — пульсу немає. */
    public val heartRateBpm: Int get() = raw.u8(8)

    /** Індикатор удару серця (b10 ≠ 0), перемикається на кожен удар. */
    public val heartbeatIndicator: Boolean get() = raw.u8(10) != 0

    public val minutes: Int get() = raw.u8(11)

    public val seconds: Int get() = raw.u8(12)

    /** Тривалість тренування за лічильником клавіатури, с. */
    public val elapsedSeconds: Int get() = minutes * 60 + seconds

    /** Дистанція, м: b13 × 100 + b14 (b14 = 0…99). Лічильник клавіатури обмежений 25 599 м. */
    public val distanceMeters: Int get() = raw.u8(13) * 100 + raw.u8(14)

    /** Байти з поки невідомим значенням (у всіх дампах 0): b1, b9. */
    public val reservedB1: Int get() = raw.u8(1)
    public val reservedB9: Int get() = raw.u8(9)

    /** Копія сирих 16 байтів кадру. */
    public fun rawBytes(): ByteArray = raw.copyOf()

    override fun equals(other: Any?): Boolean = other is KeypadStatus && raw.contentEquals(other.raw)

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = buildString {
        append("KeypadStatus(speed=").append(speedTenthsKmh / 10).append('.').append(speedTenthsKmh % 10).append(" km/h")
        append(", incline=").append(inclinePercent).append(" %")
        append(", event=").append(event).append("(0x").append("%02X".format(eventCode)).append(')')
        append(", kcal=").append(caloriesKcal)
        append(", hr=").append(heartRateBpm)
        append(", t=").append("%02d:%02d".format(minutes, seconds))
        append(", dist=").append(distanceMeters).append(" m)")
    }

    public companion object {
        /**
         * Сувора перевірка — для пошуку синхронізації: [isWellFormed] плюс відомий код події
         * в b5 ([KeypadEvent], крім [KeypadEvent.UNKNOWN]). Невідомий код у хибній фазі —
         * найчастіша ознака зсуву, тож без синхронізації такий кадр не приймається.
         */
        public fun isValidFrame(frame: ByteArray): Boolean =
            isWellFormed(frame) && KeypadEvent.fromCode(frame.u8(5)) != KeypadEvent.UNKNOWN

        /**
         * Перевірка формату: довжина, заголовок, XOR та інваріанти, які виконуються в усіх
         * записаних дампах і відсікають хибні фази синхронізації:
         * - `b1 == 0`, `b9 == 0` — байти без відомого значення, завжди 0;
         * - `b12 ≤ 59` — секунди;
         * - `b14 ≤ 99` — молодші розряди дистанції («десятково по сотнях»).
         *
         * Коли синхронізація вже є, кадр з невідомим кодом події приймається з
         * `event = UNKNOWN` (код — у [eventCode]): це валідний кадр, а не «кадрів немає».
         *
         * Ціна інваріантів: якщо інша прошивка клавіатури шле інші значення в цих байтах, її
         * кадри буде відкинуто — консоль побачить «немає валідних кадрів» і не пошле жодної
         * команди (режим «лише перегляд», ADR 0001, Р12.1), а не прийме сміття за стан.
         */
        public fun isWellFormed(frame: ByteArray): Boolean =
            frame.size == Protocol.STATUS_FRAME_LENGTH &&
                frame.u8(0) == Protocol.HEADER &&
                frame.u8(1) == 0 &&
                frame.u8(9) == 0 &&
                frame.u8(12) <= MAX_SECONDS &&
                frame.u8(14) <= MAX_DISTANCE_LOW &&
                Protocol.hasValidChecksum(frame)

        private const val MAX_SECONDS = 59
        private const val MAX_DISTANCE_LOW = 99

        /** Розбирає готовий кадр; `null`, якщо він не валідний за [isWellFormed]. */
        public fun parse(frame: ByteArray): KeypadStatus? =
            if (isWellFormed(frame)) KeypadStatus(frame.copyOf()) else null
    }
}
