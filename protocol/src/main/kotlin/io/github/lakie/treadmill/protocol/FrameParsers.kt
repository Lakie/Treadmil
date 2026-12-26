package io.github.lakie.treadmill.protocol

/** Лічильники якості потоку — для діагностики лінку. */
public data class ParserStats(
    val framesAccepted: Long,
    val candidatesRejected: Long,
    val bytesDiscarded: Long,
)

/**
 * Потоковий парсер кадрів клавіатура → планшет з пересинхронізацією за XOR.
 * Байти можна подавати шматками будь-якого розміру — кадр може розірватися між викликами.
 */
public class KeypadStatusParser {
    private val sync = FrameSynchronizer(Protocol.STATUS_FRAME_LENGTH, KeypadStatus::isValidFrame)

    public fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, onFrame: (KeypadStatus) -> Unit) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "некоректний діапазон" }
        for (i in offset until offset + length) {
            // Кадр уже перевірено синхронізатором — parse не поверне null.
            sync.push(bytes[i]) { onFrame(requireNotNull(KeypadStatus.parse(it))) }
        }
    }

    public fun feed(bytes: ByteArray): List<KeypadStatus> {
        val out = ArrayList<KeypadStatus>()
        feed(bytes) { out += it }
        return out
    }

    /**
     * Викликати, коли між байтами на лінії минуло понад [Protocol.FRAME_GAP_MS]: це межа
     * кадру, тож частково зібраний кадр відкидається. Без цього парсер теж пересинхронізується,
     * але потік однакових кадрів з `A5` у даних може тримати його в хибній фазі.
     */
    public fun onGap(): Unit = sync.onGap()

    /** Скинути стан, наприклад після перевідкриття порту. */
    public fun reset(): Unit = sync.reset()

    public val stats: ParserStats
        get() = ParserStats(sync.framesAccepted, sync.candidatesRejected, sync.bytesDiscarded)
}

/** Потоковий парсер кадрів планшет → клавіатура (для сніфера, емулятора й тестів). */
public class CommandFrameParser {
    private val sync = FrameSynchronizer(Protocol.COMMAND_FRAME_LENGTH, CommandFrame::isValidFrame)

    public fun feed(bytes: ByteArray): List<CommandFrame> {
        val out = ArrayList<CommandFrame>()
        for (b in bytes) {
            sync.push(b) { out += requireNotNull(CommandFrame.decode(it)) }
        }
        return out
    }

    /** Див. [KeypadStatusParser.onGap]. */
    public fun onGap(): Unit = sync.onGap()

    public val stats: ParserStats
        get() = ParserStats(sync.framesAccepted, sync.candidatesRejected, sync.bytesDiscarded)
}
