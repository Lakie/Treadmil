package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.Protocol
import io.github.lakie.treadmill.protocol.TreadmillLimits
import org.junit.jupiter.api.Disabled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло): правило ліміту профілю в лінку (e2845e6, a7b05ad) — «не вище ліміту; якщо фізичне
 * значення вже вище — лише вниз, до запитаного».
 *
 * Оракул [rule] записано з тексту правила, а не з коду `limitedTarget`. Кадри стану подаються
 * вручну (точний контроль над тим, що бачить лінк), гонки з клавіатурою — через [Sim] і емулятор.
 *
 * Тести з `@Disabled("BUG-…")` падають на e57be88; опис і кроки — у звіті QA.
 */
class QaLinkLimitTest {
    private val ms = 1_000_000L

    private val allowAll = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }

    private val sources: List<ControlSource> = listOf(ControlSource.LocalUi, ControlSource.Program, ControlSource.External("org.example.app"))

    private fun status(speed: Int, second: Int, incline: Int = 0, event: Int = 0): ByteArray =
        ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
            it[0] = Protocol.HEADER.toByte()
            it[3] = speed.toByte()
            it[4] = incline.toByte()
            it[5] = event.toByte()
            it[11] = (second / 60).toByte()
            it[12] = (second % 60).toByte()
            it[15] = Protocol.xor(it, 0, 15).toByte()
        }

    /** Лінк, що бачить рух зі швидкістю [speed] і нахилом [incline]; кадри подаються вручну. */
    private inner class Raw(speed: Int, incline: Int, limits: TreadmillLimits) {
        val link = TreadmillLink(policy = allowAll)
        var t = 0L
        val sent = ArrayList<CommandFrame>()

        init {
            link.setLimits(limits)
            repeat(10) { feed(speed, incline) }
        }

        fun feed(speed: Int, incline: Int = 0) {
            t += 120 * ms
            val f = status(speed, (t / 1_000_000_000L).toInt() + 1, incline)
            link.onBytes(f, 0, f.size, t)
        }

        fun tx(): CommandFrame = requireNotNull(CommandFrame.decode(requireNotNull(link.nextTxFrame(t)))).also { sent += it }

        fun speeds() = sent.filter { it.command == CommandCode.SET_SPEED }.map { it.speedTenthsKmh }

        fun inclines() = sent.filter { it.command == CommandCode.SET_INCLINE }.map { it.inclinePercent }
    }

    private fun limits(speed: Int = 220, incline: Int = 15) = TreadmillLimits(10, speed, 0, incline)

    /** Правило як текст: null — відмова (REJECTED_PROFILE_LIMIT). [min] — мінімум доріжки. */
    private fun rule(current: Int, limit: Int, requested: Int, min: Int): Int? {
        val r = maxOf(requested, min)
        return when {
            r <= limit -> r
            current > limit && r < current -> r // вище ліміту — лише вниз, до запитаного
            current < limit -> limit // нижче ліміту — до ліміту, не вище
            else -> null
        }
    }

    @Test
    fun `speed - the rule holds for every current, limit and request, from every source`() {
        val grid = listOf(10, 30, 49, 50, 51, 70, 80, 120)
        for (src in sources) for (current in grid) for (limit in listOf(30, 50, 80)) for (req in listOf(5, 10, 29, 30, 31, 49, 50, 51, 60, 79, 80, 81, 200)) {
            val raw = Raw(current, 3, limits(speed = limit))
            val res = raw.link.setSpeed(src, req)
            val exp = rule(current, limit, req, 10)
            if (exp == null) {
                assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, res, "$src cur=$current lim=$limit req=$req")
            } else {
                assertEquals(CommandResult.ACCEPTED, res, "$src cur=$current lim=$limit req=$req")
                raw.tx()
                assertEquals(listOf(exp), raw.speeds(), "$src cur=$current lim=$limit req=$req")
            }
        }
    }

    @Test
    fun `incline - the rule holds for every current, limit and request, from every source`() {
        for (src in sources) for (current in listOf(0, 2, 4, 5, 6, 9)) for (limit in listOf(0, 3, 5)) for (req in 0..10) {
            val raw = Raw(40, current, limits(incline = limit))
            val res = raw.link.setIncline(src, req)
            val exp = rule(current, limit, req, 0)
            if (exp == null) {
                assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, res, "$src cur=$current lim=$limit req=$req")
            } else {
                assertEquals(CommandResult.ACCEPTED, res, "$src cur=$current lim=$limit req=$req")
                raw.tx()
                assertEquals(listOf(exp), raw.inclines(), "$src cur=$current lim=$limit req=$req")
            }
        }
    }

    @Test
    fun `consecutive taps above the limit - each tap down is accepted, a tap up is refused, nothing goes above the physical speed`() {
        val raw = Raw(80, 0, limits(speed = 50))
        assertEquals(CommandResult.ACCEPTED, raw.link.setSpeed(ControlSource.LocalUi, 79))
        assertEquals(CommandResult.ACCEPTED, raw.link.setSpeed(ControlSource.LocalUi, 78))
        assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, raw.link.setSpeed(ControlSource.LocalUi, 80))
        repeat(3) { raw.tx() }
        assertEquals(listOf(78, 78), raw.speeds(), "лише останній дотик, два кадри")
        // Доріжка дійшла до 7,8: «▲» на 7,9 — уже вгору, відмова; «▼» — далі вниз.
        repeat(3) { raw.feed(78) }
        assertEquals(CommandResult.REJECTED_PROFILE_LIMIT, raw.link.setSpeed(ControlSource.LocalUi, 79))
        assertEquals(CommandResult.ACCEPTED, raw.link.setSpeed(ControlSource.LocalUi, 77))
        repeat(3) { raw.tx() }
        assertTrue(raw.speeds().all { it <= 78 }, "${raw.speeds()}")
    }

    @Test
    fun `lowering the limit while above it does not command anything by itself`() {
        val raw = Raw(80, 6, limits())
        raw.link.setLimits(limits(speed = 50, incline = 3))
        repeat(5) {
            raw.feed(80, 6)
            raw.tx()
        }
        assertTrue(raw.sent.all { it.command == CommandCode.NONE }, "${raw.sent}")
    }

    @Test
    fun `SET_SPEED above the incline limit repeats the current incline, it never sends a higher one`() {
        val raw = Raw(80, 6, limits(speed = 50, incline = 3))
        assertEquals(CommandResult.ACCEPTED, raw.link.setSpeed(ControlSource.LocalUi, 70))
        raw.tx()
        val f = raw.sent.single { it.command == CommandCode.SET_SPEED }
        assertEquals(6, f.inclinePercent, "SET_SPEED несе поточний нахил, а не ліміт і не вищий")
        assertEquals(CommandResult.ACCEPTED, raw.link.setIncline(ControlSource.LocalUi, 5))
        repeat(2) { raw.tx() }
        assertTrue(raw.sent.filter { it.command == CommandCode.SET_INCLINE }.all { it.speedTenthsKmh <= 80 && it.inclinePercent == 5 }, "${raw.sent}")
    }

    @Test
    fun `start with a limit - START and the sequence never exceed the limit`() {
        val sim = Sim(TreadmillLink(policy = allowAll))
        sim.link.setLimits(limits(speed = 40, incline = 2))
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.LocalUi, 90, 8))
        sim.run(8_000)
        assertTrue(sim.sent.filter { it.command == CommandCode.SET_SPEED }.all { it.speedTenthsKmh <= 40 }, "${sim.sent}")
        assertTrue(sim.sent.filter { it.command == CommandCode.SET_INCLINE }.all { it.inclinePercent <= 2 }, "${sim.sent}")
        assertTrue(sim.treadmill.speedTenthsKmh <= 40 && sim.treadmill.inclinePercent <= 2)
    }

    /**
     * Одиночний хибний кадр (A, X, A — фільтр аномалій лінку) зі швидкістю вище ліміту не повинен
     * відкривати «лише вниз до запитаного»: справжнє фізичне значення — A, нижче ліміту.
     */
    @Test
    @Disabled("BUG-29: правило ліміту читає непідтверджений (підозрілий) кадр — одиночний хибний кадр пропускає команду вище ліміту")
    fun `BUG-29 a single anomalous frame above the limit does not let a request above the limit through`() {
        for (src in sources) {
            val raw = Raw(40, 0, limits(speed = 50))
            raw.feed(200) // хибний кадр: 20,0 км/год
            val res = raw.link.setSpeed(src, 150)
            raw.feed(40) // A, X, A: аномалію знято, полотно весь час 4,0
            repeat(3) { raw.tx() }
            assertTrue(raw.speeds().all { it <= 50 }, "$src: $res, надіслано ${raw.speeds()} при ліміті 50")
        }
    }

    @Test
    @Disabled("BUG-29: те саме для нахилу")
    fun `BUG-29 a single anomalous incline frame above the limit does not let a request above the limit through`() {
        val raw = Raw(40, 1, limits(incline = 3))
        raw.feed(40, 12)
        val res = raw.link.setIncline(ControlSource.External("org.example.app"), 10)
        raw.feed(40, 1)
        repeat(3) { raw.tx() }
        assertTrue(raw.inclines().all { it <= 3 }, "$res, надіслано ${raw.inclines()} при ліміті 3")
    }

    @Test
    fun `a keypad press seen before the queued SET goes out drops it - the belt keeps the human value`() {
        // Фізичне 8,0 > ліміт 5,0; екран просить 7,0 (вниз). Людина тисне пресет 3,0 на клавіатурі.
        val raw = Raw(80, 0, limits(speed = 50))
        assertEquals(CommandResult.ACCEPTED, raw.link.setSpeed(ControlSource.LocalUi, 70))
        raw.feed(30)
        raw.feed(30)
        repeat(3) { raw.tx() }
        assertEquals(emptyList(), raw.speeds(), "після ручної зміни черга викинута")
        // Підозра (один кадр) — команда притримана, а не надіслана.
        val raw2 = Raw(80, 0, limits(speed = 50))
        assertEquals(CommandResult.ACCEPTED, raw2.link.setSpeed(ControlSource.LocalUi, 70))
        raw2.feed(30)
        raw2.tx()
        assertEquals(emptyList(), raw2.speeds(), "під час підозри SET_SPEED не йде")
    }

    /** Як [Sim], але з часом передачі кожного кадру (мс). */
    private class TimedSim(val link: TreadmillLink, val treadmill: VirtualTreadmill = VirtualTreadmill()) {
        var nowMs = 0L
        private var nextTxMs = 0L
        val sent = ArrayList<Pair<Long, CommandFrame>>()
        val now: Long get() = nowMs * 1_000_000L

        fun run(durationMs: Long) {
            val end = nowMs + durationMs
            while (nowMs < end) step()
        }

        fun runUntil(maxMs: Long, condition: (LinkSnapshot) -> Boolean): Boolean {
            val end = nowMs + maxMs
            while (nowMs < end) {
                step()
                if (condition(link.snapshot(now))) return true
            }
            return false
        }

        private fun step() {
            nowMs++
            treadmill.drain(now) { b -> link.onBytes(byteArrayOf(b.value), 0, 1, b.atNanos) }
            if (nowMs >= nextTxMs) {
                nextTxMs += 200
                val bytes = link.nextTxFrame(now) ?: return
                sent += nowMs to requireNotNull(CommandFrame.decode(bytes))
                treadmill.receive(bytes)
            }
        }
    }

    /**
     * Гонка на емуляторі: команда «вниз до 7,0» прийнята при 8,0 (ліміт 5,0), людина тисне пресет
     * 3,0 у різний момент. Полотно лишається на 7,0 (вище ліміту, натискання втрачено) лише тоді,
     * коли кадр SET_SPEED (перший чи повтор) пішов до того, як лінк отримав кадр стану з 3,0 — менше
     * одного періоду передачі після натискання. Це властивість протоколу; ширину вікна фіксуємо.
     */
    @Test
    fun `keypad race on the emulator - a queued SET overrides a keypad press only if it left within one tx period after the press`() {
        var overridden = 0
        var total = 0
        for (offset in 0 until 420 step 3) {
            total++
            val sim = TimedSim(TreadmillLink(policy = allowAll))
            sim.treadmill.pressStart()
            assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING })
            sim.treadmill.pressSpeedPreset(80)
            sim.run(1_500)
            sim.link.setLimits(limits(speed = 50))
            sim.run(300L + offset % 200)
            assertEquals(CommandResult.ACCEPTED, sim.link.setSpeed(ControlSource.LocalUi, 70))
            sim.run(offset.toLong())
            val pressAt = sim.nowMs
            sim.treadmill.pressSpeedPreset(30)
            sim.run(2_000)
            val final = sim.treadmill.speedTenthsKmh
            assertTrue(final == 30 || final == 70, "offset $offset: $final")
            if (final == 70) {
                overridden++
                val firstSetAfter = sim.sent.first { it.second.command == CommandCode.SET_SPEED && it.first >= pressAt }.first
                assertTrue(firstSetAfter - pressAt in 0..200, "offset $offset: SET о $firstSetAfter мс, натискання о $pressAt мс")
            }
        }
        println("QA: натискання перекрите командою лінку в $overridden з $total зсувів")
    }
}
