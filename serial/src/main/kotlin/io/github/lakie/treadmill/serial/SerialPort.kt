package io.github.lakie.treadmill.serial

import io.github.lakie.treadmill.link.Transport
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * UART лінку клавіатури (`/dev/ttyS3` на R804): raw 9600 8N1, без ехо й керування потоком.
 *
 * - [read] чекає дані до таймауту і запам'ятовує момент читання ([lastReadNanos],
 *   CLOCK_MONOTONIC — та сама шкала, що й `System.nanoTime()` на Android).
 * - [close] будить [read], що чекає, і закриває дескриптор. **Нічого не пише в порт.**
 *
 * Потоки: один читач (потік лінку) і будь-який потік для [close]; [write] — з потоку лінку.
 */
public class SerialPort private constructor(
    private var fd: Int,
    private val wakeRead: Int,
    private val wakeWrite: Int,
    /** Відкрито лише на читання ([openReadOnly]): [write] кидає виняток. */
    public val readOnly: Boolean,
) : Transport {
    private val ioLock = ReentrantLock()

    /** Запис і закриття не перетинаються: інакше write міг би піти в уже перевикористаний fd. */
    private val writeLock = ReentrantLock()

    @Volatile
    private var closed = false
    private val readTime = LongArray(1)

    /** Момент останнього успішного читання (нс, CLOCK_MONOTONIC). */
    @Volatile
    public var lastReadNanos: Long = 0
        private set

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        return ioLock.withLock {
            if (closed) return -1
            val n = nativeRead(fd, wakeRead, buffer, timeoutMs.coerceAtLeast(0), readTime)
            if (n > 0) lastReadNanos = readTime[0]
            n
        }
    }

    override val readTimestampNanos: Long? get() = lastReadNanos.takeIf { it != 0L }

    override fun write(frame: ByteArray) {
        if (readOnly) throw IOException("порт відкрито лише на читання")
        writeLock.withLock {
            if (closed) throw IOException("порт закрито")
            nativeWrite(fd, frame)
        }
    }

    override fun close() {
        writeLock.withLock {
            if (closed) return
            closed = true
        }
        nativeWake(wakeWrite)
        ioLock.withLock {
            writeLock.withLock {
                nativeClose(fd)
                fd = -1
            }
            nativeClose(wakeRead)
            nativeClose(wakeWrite)
        }
    }

    public companion object {
        public const val DEFAULT_PATH: String = "/dev/ttyS3"
        public const val DEFAULT_BAUD: Int = 9600

        init {
            System.loadLibrary("treadmill_serial")
        }

        @Throws(IOException::class)
        public fun open(path: String = DEFAULT_PATH, baud: Int = DEFAULT_BAUD): SerialPort = open(path, baud, readOnly = false)

        /**
         * Лише читання (ADR 0001, Р7.1: `:updater`, коли сервіс недоступний). Вхідний буфер не
         * скидається. Увага: два читачі одного tty ділять між собою байти — не тримати відкритим довго.
         */
        @Throws(IOException::class)
        public fun openReadOnly(path: String = DEFAULT_PATH, baud: Int = DEFAULT_BAUD): SerialPort = open(path, baud, readOnly = true)

        private fun open(path: String, baud: Int, readOnly: Boolean): SerialPort {
            val pipe = nativeWakePipe()
            val fd = try {
                nativeOpen(path, baud, readOnly)
            } catch (e: IOException) {
                nativeClose(pipe[0])
                nativeClose(pipe[1])
                throw e
            }
            return SerialPort(fd, pipe[0], pipe[1], readOnly)
        }

        @JvmStatic private external fun nativeOpen(path: String, baud: Int, readOnly: Boolean): Int

        @JvmStatic private external fun nativeRead(fd: Int, wakeFd: Int, buffer: ByteArray, timeoutMs: Int, outNanos: LongArray): Int

        @JvmStatic private external fun nativeWrite(fd: Int, data: ByteArray)

        @JvmStatic private external fun nativeWakePipe(): IntArray

        @JvmStatic private external fun nativeWake(wakeWriteFd: Int)

        @JvmStatic private external fun nativeClose(fd: Int)
    }
}
