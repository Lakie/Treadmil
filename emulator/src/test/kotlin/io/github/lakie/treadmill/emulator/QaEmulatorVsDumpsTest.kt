package io.github.lakie.treadmill.emulator

import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Commands
import io.github.lakie.treadmill.protocol.KeypadEvent
import io.github.lakie.treadmill.protocol.KeypadStatus
import io.github.lakie.treadmill.protocol.KeypadStatusParser
import org.junit.jupiter.api.Disabled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 1: емулятор проти дампів `docs/protocol/dumps/` (послідовності з
 * `tools/uart-sniffer/host/frames.py --decode`). Команди подаються як на справжньому лінку:
 * кадр кожні 200 мс, команда — 2 кадри, далі порожні.
 */
class QaEmulatorVsDumpsTest {
    private class Line {
        val treadmill = VirtualTreadmill()
        private val parser = KeypadStatusParser()
        val frames = ArrayList<KeypadStatus>()
        private val queue = ArrayDeque<CommandFrame>()
        private var nowMs = 0L

        fun command(frame: CommandFrame) = repeat(2) { queue.addLast(frame) }

        fun run(durationMs: Long) {
            val end = nowMs + durationMs
            while (nowMs < end) {
                nowMs++
                treadmill.drain(nowMs * 1_000_000L) { b -> parser.feed(byteArrayOf(b.value), 0, 1, b.atNanos) { frames += it } }
                if (nowMs % 200 == 0L) treadmill.receive((queue.removeFirstOrNull() ?: Commands.idle()).encode())
            }
        }

        fun runLengths(from: Int): List<Pair<Int, Int>> = frames.drop(from).fold(mutableListOf<Pair<Int, Int>>()) { acc, f ->
            val last = acc.lastOrNull()
            if (last != null && last.first == f.speedTenthsKmh) acc[acc.size - 1] = last.first to last.second + 1 else acc += f.speedTenthsKmh to 1
            acc
        }
    }

    private fun startAndReachSpeed(line: Line, speed: Int) {
        line.run(1_000)
        line.command(Commands.start(speed))
        line.run(5_000)
        line.command(Commands.setSpeed(speed, 0))
        line.run(1_000)
        assertEquals(speed, line.frames.last().speedTenthsKmh)
    }

    @Test
    fun `START from the tablet - 01 echoed on both START frames, digits about 1 s each, then 0_3 with the timer`() {
        // Дамп tx-start-stop / tx-speed-cmd21: 01 (b3=3) ×2 через ~240 мс, далі 3 ×7, 2 ×9, 1 ×8, потім 3 і t=00:01.
        val line = Line()
        line.run(1_000)
        val from = line.frames.size
        line.command(Commands.start(100))
        line.run(5_000)
        val tail = line.frames.drop(from)
        val starts = tail.withIndex().filter { it.value.event == KeypadEvent.START }
        assertEquals(2, starts.size, "луна 01 на кожен кадр START")
        assertTrue(starts.all { it.value.speedTenthsKmh == 3 }, "у кадрах 01 b3 = 3")
        val runs = line.runLengths(from + starts.first().index)
        assertEquals(listOf(3, 2, 1, 3), runs.take(4).map { it.first })
        runs.take(3).forEach { (digit, n) -> assertTrue(n in 7..10, "цифра $digit тримається $n кадрів (≈1 с)") }
        assertTrue(line.frames.last().elapsedSeconds >= 1, "таймер іде на 0.3 км/год")
        assertEquals(3, line.frames.last().speedTenthsKmh)
    }

    @Test
    fun `STOP while running - only 63 frames falling by at most 0_1 per frame, then exactly one 02 at speed 0, then 00`() {
        val line = Line()
        startAndReachSpeed(line, 40)
        val from = line.frames.size
        line.command(Commands.stop())
        line.run(8_000)
        val tail = line.frames.drop(from).dropWhile { it.event == KeypadEvent.NONE && it.speedTenthsKmh == 40 }
        val braking = tail.takeWhile { it.event == KeypadEvent.BRAKING }
        assertTrue(braking.size >= 30, "гальмування від 4.0 км/год ≈ 5 с (дамп tx-speed40-incline3): ${braking.size} кадрів")
        assertTrue(braking.zipWithNext().all { (a, b) -> b.speedTenthsKmh in a.speedTenthsKmh - 1..a.speedTenthsKmh })
        val after = tail.drop(braking.size)
        assertEquals(KeypadEvent.STOP, after.first().event)
        assertEquals(0, after.first().speedTenthsKmh)
        assertTrue(after.drop(1).all { it.event == KeypadEvent.NONE && it.speedTenthsKmh == 0 })
        assertEquals(0, after.last().inclinePercent)
    }

    // ------------------------------------------------------------------------------------------
    // BUG-6 (minor): кінець гальмування в емуляторі не як у дампах.
    // tx-speed-cmd21 (STOP з 1.0): 63 з b3=10 ×4 (швидкість ще не падає), 9, 8, 7, 6, 6, 5, 4,
    //   потім одразу b3=0 з 02 — від 0.4 до нуля стрибком.
    // tx-start-stop (STOP на 0.3): одразу 02 з b3=0, кадрів 63 немає.
    // Емулятор: перший кадр 63 вже на 0.9, спадає до 0.1, на 0.3 теж гальмує через 63.
    // ------------------------------------------------------------------------------------------

    @Disabled("BUG-6: гальмування в емуляторі закінчується на 0.1, а не стрибком з ≤0.4; немає утримання на початку")
    @Test
    fun `BUG-6a STOP from 1_0 km per h - like the dump, speed held for the first 63 frames and the last 63 frame is at 0_4`() {
        val line = Line()
        startAndReachSpeed(line, 10)
        val from = line.frames.size
        line.command(Commands.stop())
        line.run(4_000)
        val braking = line.frames.drop(from).filter { it.event == KeypadEvent.BRAKING }.map { it.speedTenthsKmh }
        assertTrue(braking.take(3).all { it == 10 }, "перші кадри 63 на 1.0 км/год: $braking")
        assertEquals(4, braking.last(), "останній кадр 63 на 0.4, далі 0 з 02: $braking")
    }

    @Disabled("BUG-6: STOP на 0.3 км/год у дампі дає одразу 02, без 63")
    @Test
    fun `BUG-6b STOP at 0_3 km per h right after the countdown gives 02 without braking frames`() {
        val line = Line()
        line.run(1_000)
        line.command(Commands.start(10))
        line.run(5_000)
        assertEquals(3, line.frames.last().speedTenthsKmh)
        val from = line.frames.size
        line.command(Commands.stop())
        line.run(1_500)
        val tail = line.frames.drop(from)
        assertEquals(0, tail.count { it.event == KeypadEvent.BRAKING }, "дамп tx-start-stop: без 63")
        assertTrue(tail.any { it.event == KeypadEvent.STOP && it.speedTenthsKmh == 0 })
    }
}
