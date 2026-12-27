package io.github.lakie.treadmill.link

import java.io.Closeable
import java.io.IOException

/**
 * Байтовий канал до клавіатури: `/dev/ttyS3` (`:serial`), емулятор або запис для тестів.
 * Реалізації не мають нічого писати в порт за власною ініціативою — лише те, що передали в [write].
 */
public interface Transport : Closeable {
    /**
     * Читає доступні байти, чекаючи не довше [timeoutMs] (0 — не чекати, лише забрати наявне).
     * @return кількість прочитаних байтів; 0 — таймаут; -1 — канал закрито.
     */
    @Throws(IOException::class)
    public fun read(buffer: ByteArray, timeoutMs: Int): Int

    @Throws(IOException::class)
    public fun write(frame: ByteArray)

    /** Закриває канал. Не пише в порт жодного байта (зокрема STOP). */
    override fun close()
}

/** Монотонний час у наносекундах; у тестах — віртуальний. */
public fun interface MonotonicClock {
    public fun nanoTime(): Long

    public companion object {
        public val SYSTEM: MonotonicClock = MonotonicClock { System.nanoTime() }
    }
}
