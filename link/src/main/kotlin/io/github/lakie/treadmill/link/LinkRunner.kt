package io.github.lakie.treadmill.link

import java.io.Closeable
import java.io.IOException

/**
 * Потік обміну з портом: читає байти з часовими мітками і раз на [LinkConfig.txPeriodMs]
 * передає кадр від [TreadmillLink]. Будь-яка помилка (транспорту чи неочікувана) зупиняє потік
 * (без STOP) і **завжди** повідомляється в [onError]; перевідкриття порту — справа сервісу.
 * Винятки слухачів лінку сюди не доходять — [TreadmillLink] їх ковтає.
 */
public class LinkRunner(
    private val link: TreadmillLink,
    private val transport: Transport,
    private val config: LinkConfig = LinkConfig(),
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    private val onError: (Throwable) -> Unit = {},
) : Closeable {
    @Volatile
    private var running = false
    private var thread: Thread? = null

    @Synchronized
    public fun start() {
        check(thread == null) { "LinkRunner уже запущено" }
        running = true
        thread = Thread(::loop, "treadmill-link").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop() {
        val buffer = ByteArray(READ_BUFFER)
        val period = config.txPeriodMs * NANOS_PER_MS
        var nextTx = clock.nanoTime()
        try {
            while (running) {
                val now = clock.nanoTime()
                if (now >= nextTx) {
                    // BUG-11: спершу вичитати все, що вже лежить у порту (потік міг простояти) —
                    // рішення про повтор START/STOP приймається за свіжими кадрами, а не за «тишею».
                    if (!drain(buffer)) break
                    val frame = link.nextTxFrame(clock.nanoTime()) ?: break
                    transport.write(frame)
                    nextTx += period
                    if (nextTx < now) nextTx = now + period // відстали (наприклад, сон пристрою) — без «доганяння» пачкою
                }
                val waitMs = ((nextTx - clock.nanoTime()) / NANOS_PER_MS).coerceIn(1, config.txPeriodMs).toInt()
                val n = transport.read(buffer, waitMs)
                if (n < 0) break
                if (n > 0) link.onBytes(buffer, 0, n, clock.nanoTime())
            }
        } catch (e: IOException) {
            link.onTransportError()
            if (running) onError(e)
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            link.onTransportError()
            onError(e)
        } finally {
            running = false
        }
    }

    /** Неблокувальне вичитування RX перед передачею. `false` — канал закрито. */
    private fun drain(buffer: ByteArray): Boolean {
        repeat(MAX_DRAIN_READS) {
            val n = transport.read(buffer, 0)
            if (n < 0) return false
            if (n == 0) return true
            link.onBytes(buffer, 0, n, clock.nanoTime())
        }
        return true
    }

    /** Зупиняє потік і закриває транспорт. Нічого не пише в порт. */
    override fun close() {
        running = false
        transport.close()
        val t = synchronized(this) { thread }
        if (t != null && t != Thread.currentThread()) t.join(JOIN_TIMEOUT_MS)
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val READ_BUFFER = 256
        const val MAX_DRAIN_READS = 16
        const val JOIN_TIMEOUT_MS = 2_000L
    }
}
