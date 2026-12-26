package io.github.lakie.treadmill.protocol

/**
 * Потокова збірка кадрів фіксованої довжини `A5 … XOR` з довільного потоку байтів.
 *
 * Чому не можна просто шукати `A5`: цей байт трапляється і в даних, і як контрольна сума
 * (кадр спокою `A5 00…00 A5`), а на лінку бувають помилки кадру UART. Тому кандидат —
 * це [length] байтів від `A5`; якщо [accept] його відкидає, зсуваємося на один байт до
 * наступного `A5` всередині вже прочитаного (без втрати байтів) і пробуємо знову.
 *
 * Синхронізація. Поки синхронізації немає (старт, [reset], відкинутий кандидат), кадр
 * приймається, лише якщо одразу за ним іде `A5` — початок наступного кадру. Інакше в потоці
 * з нулів з'являються хибні кадри з валідним XOR (`A5 A8 00 A5 A8 00…00` — «кадр» з двох
 * шматків). Після прийнятого кадру наступний, що починається одразу за ним, приймається без
 * очікування — затримка лише на першому кадрі.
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

    // +1 байт — підтвердження межі кадру, поки синхронізації немає.
    private val buffer = ByteArray(length + 1)
    private var count = 0
    private var locked = false

    var framesAccepted: Long = 0
        private set

    /** Кандидати, що починались з `A5`, але не пройшли перевірку (XOR, межа кадру тощо). */
    var candidatesRejected: Long = 0
        private set

    /** Байти, відкинуті під час пошуку початку кадру. */
    var bytesDiscarded: Long = 0
        private set

    /** Додає байт; повертає копію кадру, якщо він щойно зібрався і пройшов перевірку. */
    fun push(byte: Byte): ByteArray? {
        if (count == 0 && byte.isNotHeader()) {
            bytesDiscarded++
            return null
        }
        buffer[count++] = byte
        val needed = if (locked) length else length + 1
        if (count < needed) return null

        val candidate = buffer.copyOf(length)
        val boundaryOk = locked || !buffer[length].isNotHeader()
        if (boundaryOk && accept(candidate)) {
            framesAccepted++
            // Байт підтвердження — початок наступного кадру.
            if (count > length) buffer[0] = buffer[length]
            count -= length
            locked = true
            return candidate
        }
        candidatesRejected++
        locked = false
        resyncFrom(1)
        return null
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
