package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame

/**
 * Детермінована симуляція: лінк ⇄ віртуальна доріжка у віртуальному часі (крок 1 мс).
 * Байти стану йдуть з реальними часовими мітками, кадри команд — кожні 200 мс.
 */
class Sim(
    val link: TreadmillLink = TreadmillLink(),
    val treadmill: VirtualTreadmill = VirtualTreadmill(),
) {
    var nowMs = 0L
        private set

    /** Усі передані лінком кадри команд. */
    val sent = ArrayList<CommandFrame>()

    /** false — «кабель від'єднано»: байти не доходять в обидва боки. */
    var cableConnected = true

    /** Які кадри команд доходять до доріжки (false — доріжка «ще не виконала» команду). */
    var deliver: (CommandFrame) -> Boolean = { true }

    private var nextTxMs = 0L

    val now: Long get() = nowMs * NANOS_PER_MS

    fun snapshot(): LinkSnapshot = link.snapshot(now)

    fun run(durationMs: Long) {
        val end = nowMs + durationMs
        while (nowMs < end) step()
    }

    /** Крокує до виконання умови; повертає true, якщо дочекались. */
    fun runUntil(maxMs: Long, condition: (LinkSnapshot) -> Boolean): Boolean {
        val end = nowMs + maxMs
        while (nowMs < end) {
            step()
            if (condition(snapshot())) return true
        }
        return false
    }

    private fun step() {
        nowMs++
        treadmill.drain(now) { b ->
            if (cableConnected) link.onBytes(byteArrayOf(b.value), 0, 1, b.atNanos)
        }
        if (nowMs >= nextTxMs) {
            nextTxMs += 200
            val bytes = link.nextTxFrame(now) ?: return
            val frame = requireNotNull(CommandFrame.decode(bytes)) { "лінк сформував невалідний кадр" }
            sent += frame
            if (cableConnected && deliver(frame)) treadmill.receive(bytes)
        }
    }

    fun stopFramesSent(): Int = sent.count { it.command == CommandCode.STOP }

    fun commandsSent(): List<CommandCode?> = sent.map { it.command }.filter { it != CommandCode.NONE }

    companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
