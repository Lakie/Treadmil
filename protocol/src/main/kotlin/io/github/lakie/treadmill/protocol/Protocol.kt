package io.github.lakie.treadmill.protocol

/**
 * Константи лінку «плата клавіатури ⇄ консоль R804» (docs/protocol/protocol.md,
 * docs/protocol/bodi-apk-analysis.md). UART 9600 8N1.
 */
public object Protocol {
    /** Перший байт кожного кадру в обидва боки. */
    public const val HEADER: Int = 0xA5

    /** Довжина кадру клавіатура → планшет (стан доріжки). */
    public const val STATUS_FRAME_LENGTH: Int = 16

    /** Довжина кадру планшет → клавіатура (команда). */
    public const val COMMAND_FRAME_LENGTH: Int = 12

    /** Другий байт кадру команди: `TREADMILL_STATUS1` у штатному застосунку. */
    public const val COMMAND_TYPE_STATUS1: Int = 0xA8

    /** `TREADMILL_STATUS2` — є в штатному застосунку, але не використовується. */
    public const val COMMAND_TYPE_STATUS2: Int = 0xAA

    /**
     * Пауза між байтами, яка вважається межею кадру. Байти всередині кадру йдуть з кроком
     * ~5 мс, між кадрами клавіатура мовчить ~40 мс (кадр — кожні ~120 мс).
     */
    public const val FRAME_GAP_MS: Long = 20

    /** Період передачі кадрів команд штатним застосунком. */
    public const val COMMAND_PERIOD_MS: Long = 200

    /** Скільки кадрів поспіль несе код команди; в решті кадрів `CMD = 0` (ADR 0001, Р1). */
    public const val COMMAND_REPEAT_FRAMES: Int = 2

    /** XOR байтів `[from, toExclusive)`. Контрольна сума обох типів кадрів — XOR усіх байтів, крім останнього. */
    public fun xor(bytes: ByteArray, from: Int = 0, toExclusive: Int = bytes.size): Int {
        require(from in 0..toExclusive && toExclusive <= bytes.size) { "діапазон [$from, $toExclusive) поза масивом ${bytes.size}" }
        var x = 0
        for (i in from until toExclusive) x = x xor (bytes[i].toInt() and 0xFF)
        return x
    }

    /** Чи збігається останній байт кадру з XOR решти. */
    public fun hasValidChecksum(frame: ByteArray): Boolean =
        frame.isNotEmpty() && Protocol.xor(frame, 0, frame.size - 1) == (frame[frame.size - 1].toInt() and 0xFF)
}

internal fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

internal fun ByteArray.u16be(index: Int): Int = (u8(index) shl 8) or u8(index + 1)

/** `A5 00 …` — шістнадцятковий рядок для логів і повідомлень тестів. */
public fun ByteArray.toHexString(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
