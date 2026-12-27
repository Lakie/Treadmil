package io.github.lakie.treadmill.protocol

/** Лічильники якості потоку — для діагностики лінку. */
private const val GAP_NANOS: Long = Protocol.FRAME_GAP_MS * 1_000_000

public data class ParserStats(
    val framesAccepted: Long,
    val candidatesRejected: Long,
    val bytesDiscarded: Long,
)

/**
 * Потоковий парсер кадрів клавіатура → планшет з пересинхронізацією.
 * Байти можна подавати шматками будь-якого розміру — кадр може розірватися між викликами.
 *
 * Основний API для читання з порту — [feed] з `timestampNanos`: парсер сам бачить паузи між
 * кадрами (> [Protocol.FRAME_GAP_MS]) і за ними пересинхронізується. Без часових міток
 * періодичний потік однакових кадрів з `A5` у даних принципово неоднозначний.
 */
public class KeypadStatusParser {
    private val sync = FrameSynchronizer(Protocol.STATUS_FRAME_LENGTH) { frame, searching ->
        if (searching) KeypadStatus.isValidFrame(frame) else KeypadStatus.isWellFormed(frame)
    }
    private var lastTimestampNanos: Long? = null

    /**
     * Подає шматок, прочитаний з порту в момент [timestampNanos] (монотонний час,
     * `System.nanoTime()`). Якщо від попереднього шматка минуло більше [Protocol.FRAME_GAP_MS],
     * перед ним була пауза — межа кадру ([onGap]). Затримка потоку читання дає хибну паузу,
     * яка коштує щонайбільше кількох кадрів, але не дає хибного кадру.
     */
    public fun feed(bytes: ByteArray, offset: Int, length: Int, timestampNanos: Long, onFrame: (KeypadStatus) -> Unit) {
        val last = lastTimestampNanos
        if (last != null && timestampNanos - last > GAP_NANOS) sync.onGap()
        lastTimestampNanos = timestampNanos
        feed(bytes, offset, length, onFrame)
    }

    /** Чи є синхронізація (останній кандидат прийнято). */
    public val isSynchronized: Boolean get() = sync.isSynchronized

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
    public fun reset() {
        sync.reset()
        lastTimestampNanos = null
    }

    public val stats: ParserStats
        get() = ParserStats(sync.framesAccepted, sync.candidatesRejected, sync.bytesDiscarded)
}

/** Потоковий парсер кадрів планшет → клавіатура (для сніфера, емулятора й тестів). */
public class CommandFrameParser {
    private val sync = FrameSynchronizer(Protocol.COMMAND_FRAME_LENGTH) { frame, _ -> CommandFrame.isValidFrame(frame) }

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
