package io.github.lakie.treadmill.protocol

/**
 * Потокова збірка кадрів фіксованої довжини `A5 … XOR` з довільного потоку байтів.
 *
 * Чому не можна просто шукати `A5` і перевіряти XOR: XOR усіх байтів кадру дорівнює 0, тож у
 * потоці однакових кадрів XOR сходиться для будь-якого циклічного зсуву, який починається з
 * `A5`. А `A5` трапляється не лише в заголовку: контрольна сума кадру спокою, 16.5 км/год (b3),
 * 165 ккал (b7), пульс 165 (b8), 16.5 км (b13). Тому захист має три рівні:
 *
 * 1. [accept] перевіряє не лише XOR, а й інваріанти формату (для кадрів стану — див.
 *    [KeypadStatus.isValidFrame]).
 * 2. Без синхронізації (старт, [reset], [onGap], відкинутий кандидат) кадр приймається лише
 *    тоді, коли **два кандидати поспіль у тій самій фазі** валідні; тоді віддаються обидва.
 *    Хибна фаза рідко проходить інваріанти двічі поспіль, бо дані між кадрами змінюються
 *    (таймер, дистанція). Після синхронізації кадри віддаються одразу по одному.
 * 3. [onGap] — пауза на лінії. Клавіатура шле кадр за ~80 мс і мовчить ~40 мс до наступного,
 *    тож пауза означає межу кадру: частково зібраний кандидат відкидається. Це виводить
 *    із хибної фази навіть потік ідентичних кадрів, де (1) і (2) безсилі.
 *
 * Не потокобезпечний: один екземпляр — один потік читання.
 */
internal class FrameSynchronizer(
    private val length: Int,
    private val accept: (ByteArray) -> Boolean,
) {
    init {
        require(length >= 2) { "довжина кадру $length < 2" }
    }

    // Без синхронізації потрібні два кандидати поспіль.
    private val buffer = ByteArray(2 * length)
    private var count = 0
    private var locked = false

    var framesAccepted: Long = 0
        private set

    /** Кандидати, що починались з `A5`, але не пройшли перевірку (XOR, інваріанти, друга фаза). */
    var candidatesRejected: Long = 0
        private set

    /** Байти, відкинуті під час пошуку початку кадру або через паузу посеред кадру. */
    var bytesDiscarded: Long = 0
        private set

    /** Додає байт; для кожного щойно прийнятого кадру викликає [onFrame] з копією його байтів. */
    fun push(byte: Byte, onFrame: (ByteArray) -> Unit) {
        if (count == 0 && byte.isNotHeader()) {
            bytesDiscarded++
            return
        }
        buffer[count++] = byte
        val needed = if (locked) length else 2 * length
        if (count < needed) return

        val first = buffer.copyOfRange(0, length)
        val second = if (locked) null else buffer.copyOfRange(length, 2 * length)
        if (accept(first) && (second == null || accept(second))) {
            count = 0
            locked = true
            framesAccepted++
            onFrame(first)
            if (second != null) {
                framesAccepted++
                onFrame(second)
            }
            return
        }
        candidatesRejected++
        locked = false
        resyncFrom(1)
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
    }

    private fun resyncFrom(start: Int) {
        var next = start
        while (next < count && buffer[next].isNotHeader()) next++
        bytesDiscarded += next
        buffer.copyInto(buffer, destinationOffset = 0, startIndex = next, endIndex = count)
        count -= next
    }

    private fun Byte.isNotHeader(): Boolean = (toInt() and 0xFF) != Protocol.HEADER
}
