package io.github.lakie.treadmill.emulator

import io.github.lakie.treadmill.protocol.Commands
import io.github.lakie.treadmill.protocol.KeypadEvent
import io.github.lakie.treadmill.protocol.KeypadStatus
import io.github.lakie.treadmill.protocol.KeypadStatusParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VirtualTreadmillTest {
    private val ms = 1_000_000L

    /** Проганяє емулятор до [untilMs] і повертає всі кадри (через справжній парсер, з часом). */
    private class Harness {
        val treadmill = VirtualTreadmill()
        val parser = KeypadStatusParser()
        val frames = ArrayList<KeypadStatus>()
        var nowMs = 0L

        /** Як лінк: кожна команда — 2 кадри, далі порожній кадр. */
        fun send(frame: io.github.lakie.treadmill.protocol.CommandFrame) {
            treadmill.receive(frame.encode() + frame.encode() + Commands.idle().encode())
        }

        fun run(durationMs: Long) {
            val end = nowMs + durationMs
            while (nowMs < end) {
                nowMs++
                treadmill.drain(nowMs * 1_000_000L) { b ->
                    parser.feed(byteArrayOf(b.value), 0, 1, b.atNanos) { frames += it }
                }
            }
        }
    }

    @Test
    fun `idle frames every 120 ms with byte spacing 5 ms`() {
        val t = VirtualTreadmill()
        val bytes = ArrayList<VirtualTreadmill.TimedByte>()
        t.drain(1_000 * ms) { bytes += it }
        assertEquals(8 * 16 + 9, bytes.size) // кадри в 0, 120, …, 960 мс; з останнього — байти до 1000 мс
        assertEquals(5 * ms, bytes[1].atNanos - bytes[0].atNanos)
        assertEquals(120 * ms, bytes[16].atNanos - bytes[0].atNanos)
    }

    @Test
    fun `keypad start gives event 01, countdown 3-2-1, then 0_3 km per h and the timer`() {
        val h = Harness()
        h.run(500)
        h.treadmill.pressStart()
        h.run(6_000)
        val f = h.frames
        assertEquals(1, f.count { it.event == KeypadEvent.START })
        val afterStart = f.dropWhile { it.event != KeypadEvent.START }.map { it.speedTenthsKmh }
        val distinct = afterStart.fold(mutableListOf<Int>()) { acc, v -> if (acc.lastOrNull() != v) acc += v; acc }
        assertEquals(listOf(3, 2, 1, 3), distinct.take(4))
        assertTrue(f.last().elapsedSeconds >= 2, "таймер іде: ${f.last()}")
        f.forEach { assertTrue(KeypadStatus.isValidFrame(it.rawBytes()), "кадр емулятора не валідний: $it") }
    }

    @Test
    fun `START command ignores speed, SET_SPEED and SET_INCLINE apply, STOP brakes 0_1 per frame then 02`() {
        val h = Harness()
        h.run(300)
        h.send(Commands.start(40))
        h.run(4_500)
        assertEquals(3, h.frames.last().speedTenthsKmh, "після відліку 0.3 км/год, не 4.0")
        h.send(Commands.setSpeed(40, 0))
        h.run(500)
        assertEquals(40, h.frames.last().speedTenthsKmh)
        h.send(Commands.setIncline(40, 3))
        h.run(500)
        assertEquals(3, h.frames.last().inclinePercent)
        val before = h.frames.size
        h.send(Commands.stop())
        h.run(6_000)
        val tail = h.frames.drop(before)
        val braking = tail.filter { it.event == KeypadEvent.BRAKING }.map { it.speedTenthsKmh }
        assertTrue(braking.size >= 30, "гальмування: $braking")
        assertTrue(braking.take(4).all { it == 40 }, "утримання на початку: $braking")
        assertTrue(braking.drop(4).zipWithNext().all { (a, b) -> b == a - 1 })
        assertEquals(4, braking.last(), "останній 63 на 0.4, далі стрибок у 0")
        assertEquals(1, tail.count { it.event == KeypadEvent.STOP })
        assertEquals(0, h.frames.last().speedTenthsKmh)
        assertEquals(0, h.frames.last().inclinePercent, "після стопу нахил → 0")
        assertEquals(0, h.frames.last().distanceMeters, "другий кадр STOP скидає підсумок, як на доріжці")
    }

    @Test
    fun `single keypad stop keeps the summary, second press resets it`() {
        val h = Harness()
        h.treadmill.pressStart()
        h.run(8_000)
        h.treadmill.pressStop()
        h.run(2_000)
        assertTrue(h.frames.last().distanceMeters > 0 || h.frames.last().elapsedSeconds > 0, "підсумок: ${h.frames.last()}")
        h.treadmill.pressStop()
        h.run(300)
        assertEquals(0, h.frames.last().elapsedSeconds)
        assertEquals(0, h.frames.last().distanceMeters)
    }

    @Test
    fun `key pull gives one QUICK_STOP and blocks start until the key is back`() {
        val h = Harness()
        h.treadmill.pressStart()
        h.run(5_000)
        h.treadmill.pullKey()
        h.run(500)
        assertEquals(1, h.frames.count { it.event == KeypadEvent.QUICK_STOP })
        assertEquals(0, h.frames.last().speedTenthsKmh)
        h.treadmill.pressStart()
        h.run(500)
        assertEquals(VirtualTreadmill.Phase.IDLE, h.treadmill.phase)
        h.treadmill.insertKey()
        h.treadmill.pressStart()
        h.run(200)
        assertEquals(VirtualTreadmill.Phase.COUNTDOWN, h.treadmill.phase)
    }

    @Test
    fun `keypad presets and pulse`() {
        val h = Harness()
        h.treadmill.pressStart()
        h.run(4_500)
        h.treadmill.pressSpeedPreset(80)
        h.treadmill.pressInclinePreset(6)
        h.treadmill.pressSpeedUp()
        h.treadmill.setHeartRate(84)
        h.run(3_000)
        val last = h.frames.last()
        assertEquals(81, last.speedTenthsKmh)
        assertEquals(6, last.inclinePercent)
        assertEquals(84, last.heartRateBpm)
        assertTrue(h.frames.takeLast(20).map { it.heartbeatIndicator }.toSet().size == 2, "індикатор удару блимає")
    }
}
