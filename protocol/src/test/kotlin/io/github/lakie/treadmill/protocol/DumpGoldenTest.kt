package io.github.lakie.treadmill.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Золоті тести (ADR 0001, Р3): проганяємо всі дампи docs/protocol/dumps і звіряємо поля
 * зі значеннями, зафіксованими в протоколі під час запису.
 */
class DumpGoldenTest {

    @Test
    fun `every dump parses with valid frames and plausible fields`() {
        val dumps = Dumps.all()
        assertTrue(dumps.size >= 9, "очікується щонайменше 9 дампів, знайдено ${dumps.size}")
        for (file in dumps) {
            val bytes = Dumps.stream(file, Dumps.Channel.A)
            val parser = KeypadStatusParser()
            val frames = parser.feed(bytes)
            assertTrue(frames.isNotEmpty(), "${file.name}: жодного кадру")
            // На каналі A бувають помилки кадру UART, але переважна більшість байтів — у валідних кадрах.
            val coverage = frames.size * Protocol.STATUS_FRAME_LENGTH.toDouble() / bytes.size
            assertTrue(coverage >= 0.75, "${file.name}: у валідних кадрах лише ${"%.2f".format(coverage)} байтів (${parser.stats})")
            // З паузами (як читатиме сервіс) — ті самі кадри, не менше 95 % від читання без пауз.
            val (withGaps, _) = Dumps.keypadFramesWithGaps(file)
            assertTrue(withGaps.size >= frames.size * 0.95, "${file.name}: з паузами ${withGaps.size} кадрів проти ${frames.size}")
            assertTrue(withGaps.toSet().all { it in frames.toSet() }, "${file.name}: з паузами з'явились кадри, яких немає без пауз")
            for (s in frames) {
                assertEquals(0, s.reservedB1, "${file.name}: b1 ≠ 0 у $s")
                assertEquals(0, s.reservedB9, "${file.name}: b9 ≠ 0 у $s")
                assertTrue(s.seconds in 0..59, "${file.name}: секунди ${s.seconds}")
                assertTrue(s.rawBytes()[14].toInt() and 0xFF <= 99, "${file.name}: b14 > 99 у $s")
                assertTrue(s.speedTenthsKmh <= 220, "${file.name}: швидкість у $s")
                if (s.event == KeypadEvent.UNKNOWN) fail("${file.name}: невідомий код події у $s")
            }
        }
    }

    @Test
    fun `idle - keypad sends rest frames`() {
        val frames = Dumps.keypadFrames("2026-12-26-idle-keypad-to-tablet.log")
        assertTrue(frames.size >= 4)
        frames.forEach {
            assertEquals(0, it.speedTenthsKmh)
            assertEquals(KeypadEvent.NONE, it.event)
        }
    }

    @Test
    fun `key pull - single QUICK_STOP event`() {
        val frames = Dumps.keypadFrames("2026-12-26-key-pull.log")
        assertEquals(1, frames.count { it.event == KeypadEvent.QUICK_STOP })
        assertEquals(5, frames.single { it.event == KeypadEvent.QUICK_STOP }.eventCode)
    }

    @Test
    fun `speed buttons - presets, start, braking and stop`() {
        val frames = Dumps.keypadFrames("2026-12-26-speed-buttons.frames.txt")
        val speeds = frames.map { it.speedTenthsKmh }.toSet()
        assertTrue(speeds.containsAll(listOf(40, 50, 60, 80, 100)), "пресети 4/5/6/8/10 км/год: $speeds")
        // Відлік 3-2-1 і стартова швидкість 0.3 км/год.
        assertTrue(speeds.containsAll(listOf(1, 2, 3)))
        val events = frames.map { it.event }.toSet()
        assertTrue(events.containsAll(listOf(KeypadEvent.START, KeypadEvent.BRAKING, KeypadEvent.STOP)), "$events")
        assertEquals(1, frames.count { it.event == KeypadEvent.START }, "START — рівно один кадр")
        // Гальмування: швидкість спадає на 0.1 км/год кожен кадр.
        val braking = frames.filter { it.event == KeypadEvent.BRAKING }.map { it.speedTenthsKmh }
        assertTrue(braking.zipWithNext().all { (a, b) -> b == a || b == a - 1 }, "гальмування: $braking")
        assertEquals(216, frames.maxOf { it.distanceMeters })
        assertEquals(16, frames.maxOf { it.caloriesKcal })
    }

    @Test
    fun `incline buttons - 3, 6, 9 percent`() {
        val frames = Dumps.keypadFrames("2026-12-26-incline-buttons.frames.txt")
        val inclines = frames.map { it.inclinePercent }.toSet()
        assertTrue(inclines.containsAll(listOf(3, 6, 9)), "нахил: $inclines")
        assertTrue(inclines.all { it in 0..15 })
    }

    @Test
    fun `pulse - 78 to 84 bpm and blinking heartbeat`() {
        val frames = Dumps.keypadFrames("2026-12-26-pulse.frames.txt")
        val pulses = frames.map { it.heartRateBpm }.filter { it != 0 }.toSet()
        assertTrue(pulses.isNotEmpty())
        assertTrue(pulses.all { it in 78..84 }, "пульс: $pulses")
        assertTrue(pulses.containsAll(listOf(78, 84)), "пульс: $pulses")
        assertTrue(frames.any { it.heartbeatIndicator } && frames.any { !it.heartbeatIndicator })
    }

    @Test
    fun `tx start-stop - keypad echoes START and STOP`() {
        val status = Dumps.keypadFrames("2026-12-26-tx-start-stop.log")
        assertTrue(status.any { it.event == KeypadEvent.START })
        assertTrue(status.any { it.event == KeypadEvent.STOP })
        assertEquals(
            setOf(Commands.idle(), Commands.idle(10), Commands.start(10), Commands.stop()),
            Dumps.commandFrames("2026-12-26-tx-start-stop.log").toSet(),
        )
    }

    @Test
    fun `tx speed cmd21 - SET_SPEED to 1_0 km per h is applied`() {
        val name = "2026-12-26-tx-speed-cmd21.log"
        val commands = Dumps.commandFrames(name)
        assertEquals(2, commands.count { it == Commands.setSpeed(10, 0) })
        assertTrue(commands.contains(Commands.start(10)))
        assertTrue(commands.contains(Commands.stop()))
        assertTrue(Dumps.keypadFrames(name).any { it.speedTenthsKmh == 10 && it.event == KeypadEvent.NONE })
    }

    @Test
    fun `tx speed 4_0 and incline 3 - SET_INCLINE raises the deck`() {
        val name = "2026-12-26-tx-speed40-incline3.log"
        val commands = Dumps.commandFrames(name)
        assertEquals(2, commands.count { it == Commands.setSpeed(40, 0) })
        assertEquals(2, commands.count { it == Commands.setIncline(40, 3) })
        assertEquals(2, commands.count { it == Commands.setIncline(40, 0) })
        val status = Dumps.keypadFrames(name)
        assertTrue(status.any { it.speedTenthsKmh == 40 && it.inclinePercent == 3 })
        assertEquals(40, status.maxOf { it.speedTenthsKmh })
    }

    @Test
    fun `tx incline bug - SET_INCLINE with incline 0 leaves the deck flat`() {
        val name = "2026-12-26-tx-incline-bug-zero.log"
        assertEquals(4, Dumps.commandFrames(name).count { it == Commands.setIncline(10, 0) })
        assertTrue(Dumps.keypadFrames(name).all { it.inclinePercent == 0 })
    }

    @Test
    fun `every recorded command frame is known and re-encodes byte for byte`() {
        for (file in Dumps.all().filter { it.name.endsWith(".log") }) {
            val bytes = Dumps.stream(file, Dumps.Channel.B)
            if (bytes.isEmpty()) continue
            val parser = CommandFrameParser()
            val frames = parser.feed(bytes)
            // Канал B без помилок UART; втрачаються лише обрізаний перший кадр і непідтверджений останній.
            val lost = bytes.size - frames.size * Protocol.COMMAND_FRAME_LENGTH
            assertTrue(lost < 2 * Protocol.COMMAND_FRAME_LENGTH, "${file.name}: поза кадрами $lost байтів (${parser.stats})")
            for (f in frames) {
                val known = setOf(CommandCode.NONE, CommandCode.START, CommandCode.STOP, CommandCode.SET_SPEED, CommandCode.SET_INCLINE)
                assertTrue(f.command in known, "${file.name}: несподівана команда $f")
                assertEquals(f, CommandFrame.decode(f.encode()))
            }
        }
    }
}
