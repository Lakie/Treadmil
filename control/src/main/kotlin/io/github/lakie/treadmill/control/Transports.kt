package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.link.MonotonicClock
import io.github.lakie.treadmill.link.Transport
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Звідки сервіс бере кадри: справжній порт `/dev/ttyS3` чи програмний емулятор (режим «без доріжки»). */
public enum class TransportMode { TREADMILL, EMULATOR }

/**
 * Обгортка транспорту, що рахує байти від відкриття — для гейту OTA (Р7.4): «порт відкритий
 * N мс і не дав жодного байта» = планшет без доріжки. Нічого не пише сама.
 */
public class CountingTransport(
    private val inner: Transport,
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
) : Transport {
    private val openedAtNanos = clock.nanoTime()
    private val bytes = AtomicLong()

    @Volatile
    public var readError: Boolean = false
        private set

    public val bytesSinceOpen: Long get() = bytes.get()

    public fun openForMs(nowNanos: Long = clock.nanoTime()): Long = (nowNanos - openedAtNanos) / NANOS_PER_MS

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val n = try {
            inner.read(buffer, timeoutMs)
        } catch (e: IOException) {
            readError = true
            throw e
        }
        if (n > 0) bytes.addAndGet(n.toLong())
        return n
    }

    override val readTimestampNanos: Long? get() = inner.readTimestampNanos

    override fun write(frame: ByteArray): Unit = inner.write(frame)

    override fun close(): Unit = inner.close()

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}

/**
 * Емулятор клавіатури як [Transport] у реальному часі: кадри стану кожні 120 мс, команди від
 * лінку йдуть у [VirtualTreadmill]. Кнопки клавіатури — через [keypad].
 */
public class EmulatorTransport(
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    config: VirtualTreadmill.Config = VirtualTreadmill.Config(),
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : Transport {
    private val lock = Any()
    private val treadmill = VirtualTreadmill(clock.nanoTime(), config)
    private val ready = ArrayDeque<Byte>()

    @Volatile
    private var closed = false

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val deadline = clock.nanoTime() + timeoutMs.coerceAtLeast(0) * NANOS_PER_MS
        while (true) {
            synchronized(lock) {
                if (closed) return -1
                treadmill.drain(clock.nanoTime()) { ready.addLast(it.value) }
                if (ready.isNotEmpty()) {
                    var n = 0
                    while (n < buffer.size && ready.isNotEmpty()) buffer[n++] = ready.removeFirst()
                    return n
                }
            }
            val left = deadline - clock.nanoTime()
            if (left <= 0) return 0
            sleep(minOf(POLL_MS, left / NANOS_PER_MS + 1))
        }
    }

    override fun write(frame: ByteArray) {
        synchronized(lock) {
            if (closed) throw IOException("емулятор закрито")
            treadmill.receive(frame)
        }
    }

    /** Дія з «фізичною» клавіатурою емулятора (кнопки Старт/Стоп, ключ, пульс). */
    public fun <T> keypad(block: (VirtualTreadmill) -> T): T = synchronized(lock) { block(treadmill) }

    override fun close() {
        closed = true
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val POLL_MS = 5L
    }
}
