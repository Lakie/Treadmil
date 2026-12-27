package io.github.lakie.treadmill.protocol

/**
 * Потокова збірка кадрів фіксованої довжини `A5 … XOR` з довільного потоку байтів.
 *
 * Чому не можна просто шукати `A5` і перевіряти XOR: XOR усіх байтів кадру дорівнює 0, тож у
 * потоці однакових кадрів XOR сходиться для будь-якого циклічного зсуву, який починається з
 * `A5`. А `A5` трапляється не лише в заголовку: контрольна сума кадру спокою, 16.5 км/год (b3),
 * 165 ккал (b7), пульс 165 (b8), 16.5 км (b13). Тому захист має три рівні:
 *
 * 1. [accept] перевіряє не лише XOR, а й інваріанти формату. Під час пошуку синхронізації
 *    (`searching = true`) перевірка суворіша (для кадрів стану — ще й відомий код події).
 * 2. Без синхронізації (старт, [reset], [onGap] посеред кадру, відкинутий кандидат) кадр
 *    приймається лише тоді, коли **два кандидати поспіль у тій самій фазі** валідні; тоді
 *    віддаються обидва. Після синхронізації кадри віддаються одразу по одному.
 *    Якщо перший кандидат валідний, а другий ні (наприклад, помилка UART у другому кадрі),
 *    перший запам'ятовується і віддається пізніше, коли підтвердиться пара **в тій самій фазі**
 *    (зсув у потоці кратний довжині кадру, не далі [MAX_PENDING_FRAMES] кадрів).
 * 3. [onGap] — пауза на лінії. Клавіатура шле кадр за ~80 мс і мовчить ~40 мс до наступного,
 *    тож пауза означає межу кадру: частково зібраний кандидат відкидається. Це виводить
 *    із хибної фази навіть потік ідентичних кадрів, де (1) і (2) безсилі.
 *
 * Не потокобезпечний: один екземпляр — один потік читання.
 */
internal class FrameSynchronizer(
    private val length: Int,
    /** `(кадр, searching)` → чи приймати; `searching = true` — синхронізації ще немає. */
    private val accept: (ByteArray, Boolean) -> Boolean,
) {
    init {
        require(length >= 2) { "довжина кадру $length < 2" }
    }

    // Без синхронізації потрібні два кандидати поспіль.
    private val buffer = ByteArray(2 * length)
    private var count = 0
    private var locked = false

    /** Абсолютна позиція (номер байта в потоці) наступного байта і першого байта в буфері. */
    private var streamPosition = 0L
    private var bufferStart = 0L

    /** Валідний кадр без підтвердження, що чекає пари в тій самій фазі. */
    private var pending: ByteArray? = null
    private var pendingStart = 0L

    var framesAccepted: Long = 0
        private set

    /** Кандидати, що починались з `A5`, але не пройшли перевірку (XOR, інваріанти, друга фаза). */
    var candidatesRejected: Long = 0
        private set

    /** Байти, відкинуті під час пошуку початку кадру або через паузу посеред кадру. */
    var bytesDiscarded: Long = 0
        private set

    val isSynchronized: Boolean get() = locked

    /** Додає байт; для кожного щойно прийнятого кадру викликає [onFrame] з копією його байтів. */
    fun push(byte: Byte, onFrame: (ByteArray) -> Unit) {
        val position = streamPosition++
        if (count == 0) {
            if (byte.isNotHeader()) {
                bytesDiscarded++
                return
            }
            bufferStart = position
        }
        buffer[count++] = byte
        if (locked) {
            if (count < length) return
            val frame = buffer.copyOfRange(0, length)
            if (accept(frame, false)) {
                count = 0
                emit(frame, onFrame)
            } else {
                reject()
            }
            return
        }

        if (count < 2 * length) return
        val first = buffer.copyOfRange(0, length)
        val second = buffer.copyOfRange(length, 2 * length)
        val firstOk = accept(first, true)
        if (firstOk && accept(second, true)) {
            val held = pending
            val distance = bufferStart - pendingStart
            if (held != null && distance > 0 && distance % length == 0L && distance <= MAX_PENDING_FRAMES * length) {
                emit(held, onFrame)
            }
            pending = null
            count = 0
            locked = true
            emit(first, onFrame)
            emit(second, onFrame)
            return
        }
        if (firstOk) {
            pending = first
            pendingStart = bufferStart
        }
        reject()
    }

    /**
     * Пауза на лінії (між байтами минуло більше, ніж [Protocol.FRAME_GAP_MS]): частково
     * зібраний кадр відкидається, і синхронізація вважається втраченою. Якщо пауза припала
     * точно на межу кадру (зібрано ціле число кадрів, що чекають підтвердження) — нічого не
     * змінюється. Помилкова пауза (затримка потоку читання) коштує щонайбільше кількох кадрів.
     */
    fun onGap() {
        if (count % length == 0) return
        bytesDiscarded += count
        count = 0
        locked = false
    }

    /** Скидає частково зібраний кадр і синхронізацію (наприклад, після перевідкриття порту). */
    fun reset() {
        count = 0
        locked = false
        pending = null
    }

    private fun emit(frame: ByteArray, onFrame: (ByteArray) -> Unit) {
        framesAccepted++
        onFrame(frame)
    }

    private fun reject() {
        candidatesRejected++
        locked = false
        var next = 1
        while (next < count && buffer[next].isNotHeader()) next++
        bytesDiscarded += next
        buffer.copyInto(buffer, destinationOffset = 0, startIndex = next, endIndex = count)
        count -= next
        bufferStart += next
    }

    private fun Byte.isNotHeader(): Boolean = (toInt() and 0xFF) != Protocol.HEADER

    companion object {
        /** Наскільки далеко (у кадрах) пара може підтвердити запам'ятований кадр. */
        const val MAX_PENDING_FRAMES: Int = 3
    }
}
