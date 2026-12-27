package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 1: інваріант безпеки Р1 ширше, ніж «немає STOP».
 *
 * Тест Копача ([NoAutomaticStopTest]) рахує лише кадри STOP. Мутація «при LOST лінк сам
 * шле SET_SPEED» його проходить (див. звіт QA, мутація M8). Тут — дві сильніші властивості:
 * 1. Без жодного виклику керування лінк шле лише `CMD = 0`.
 * 2. Кожен кадр команди має відповідати прийнятому (ACCEPTED) виклику: кадрів типу X не більше,
 *    ніж 2 × (прийнятих викликів, що породжують X).
 * І гонка потоків: керування з кількох потоків одночасно з RX/TX, prepareForUpdate і close.
 */
class QaInvariantTest {
    private val allowAll = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }
    private val sources = listOf(ControlSource.LocalUi, ControlSource.Program, ControlSource.External("com.kinomap"))

    @Test
    fun `without any control call the link sends only CMD 0 - keypad, cable, key, transport errors, release, close`() {
        repeat(SCENARIOS) { seed ->
            val random = Random(1_000 + seed)
            val sim = Sim(TreadmillLink(policy = allowAll))
            repeat(STEPS) {
                when (random.nextInt(12)) {
                    0 -> sim.treadmill.pressStart()
                    1 -> sim.treadmill.pressStop()
                    2 -> sim.treadmill.pressSpeedPreset(listOf(40, 50, 60, 80, 100, 160, 220).random(random))
                    3 -> sim.treadmill.pressInclinePreset(random.nextInt(0, 16))
                    4 -> sim.cableConnected = !sim.cableConnected
                    5 -> sim.treadmill.pullKey()
                    6 -> sim.treadmill.insertKey()
                    7 -> sim.link.release(sources.random(random))
                    8 -> sim.link.resume(sources.random(random))
                    9 -> sim.link.onTransportError()
                    10 -> if (random.nextInt(25) == 0) sim.link.prepareForUpdate()
                    else -> Unit
                }
                sim.run(random.nextLong(50, 4_000))
            }
            if (random.nextBoolean()) sim.link.close()
            sim.run(5_000)
            val commands = sim.sent.filter { it.command != CommandCode.NONE }
            assertEquals(emptyList(), commands.map { it.command }, "сценарій $seed: лінк сам надіслав команди")
        }
    }

    @Test
    fun `every command frame is backed by an accepted call`() {
        var nonTrivial = 0
        repeat(SCENARIOS) { seed ->
            val random = Random(2_000 + seed)
            val sim = Sim(TreadmillLink(policy = allowAll))
            var starts = 0
            var speeds = 0
            var inclines = 0
            repeat(STEPS) {
                when (random.nextInt(16)) {
                    0 -> if (sim.link.start(sources.random(random), random.nextInt(0, 300), random.nextInt(-2, 20)) == CommandResult.ACCEPTED) starts++
                    1 -> if (sim.link.setSpeed(sources.random(random), random.nextInt(0, 300)) == CommandResult.ACCEPTED) speeds++
                    2 -> if (sim.link.setIncline(sources.random(random), random.nextInt(-2, 20)) == CommandResult.ACCEPTED) inclines++
                    3 -> sim.treadmill.pressStart()
                    4 -> sim.treadmill.pressStop()
                    5 -> sim.treadmill.pressSpeedPreset(listOf(40, 50, 60, 80, 100).random(random))
                    6 -> sim.cableConnected = !sim.cableConnected
                    7 -> sim.treadmill.pullKey()
                    8 -> sim.treadmill.insertKey()
                    9 -> sim.link.release(sources.random(random))
                    10 -> sim.link.resume(sources.random(random))
                    11 -> sim.link.onTransportError()
                    12 -> if (random.nextInt(20) == 0) sim.link.prepareForUpdate()
                    else -> Unit
                }
                sim.run(random.nextLong(50, 1_500))
            }
            sim.run(5_000)
            val count = { c: CommandCode -> sim.sent.count { it.command == c } }
            assertEquals(0, count(CommandCode.STOP), "сценарій $seed: STOP без stop()")
            assertTrue(count(CommandCode.START) <= 2 * starts, "сценарій $seed: START ${count(CommandCode.START)} > 2×$starts")
            // Послідовність старту шле один SET_SPEED і щонайбільше один SET_INCLINE.
            assertTrue(count(CommandCode.SET_SPEED) <= 2 * (speeds + starts), "сценарій $seed: SET_SPEED без виклику")
            assertTrue(count(CommandCode.SET_INCLINE) <= 2 * (inclines + starts), "сценарій $seed: SET_INCLINE без виклику")
            val known = setOf(CommandCode.NONE, CommandCode.START, CommandCode.SET_SPEED, CommandCode.SET_INCLINE)
            assertTrue(sim.sent.all { it.command in known }, "сценарій $seed: неочікуваний код команди")
            if (starts + speeds + inclines > 0) nonTrivial++
        }
        assertTrue(nonTrivial > SCENARIOS / 2, "сценарії справді керують: $nonTrivial")
    }

    /**
     * Гонка: потік RX/TX (віртуальна доріжка, віртуальний час) і чотири потоки керування, які
     * викликають усе, крім stop(), включно з prepareForUpdate/close і слухачем, що сам читає snapshot.
     */
    @Test
    fun `concurrent control calls, prepareForUpdate and close never produce STOP or a crash`() {
        var totalCommands = 0
        repeat(RACE_ROUNDS) { round ->
            val link = TreadmillLink(policy = allowAll)
            val treadmill = VirtualTreadmill()
            val sent = ConcurrentLinkedQueue<CommandFrame>()
            val errors = ConcurrentLinkedQueue<Throwable>()
            val done = AtomicBoolean(false)
            val clock = AtomicLong(0)
            link.addListener { link.snapshot(clock.get()) } // повторний вхід у синхронізований лінк з того ж потоку

            val io = Thread {
                try {
                    var ms = 0L
                    while (ms < RACE_VIRTUAL_MS) {
                        ms++
                        val nowNanos = ms * 1_000_000
                        clock.set(nowNanos)
                        treadmill.drain(nowNanos) { b -> link.onBytes(byteArrayOf(b.value), 0, 1, b.atNanos) }
                        if (ms % 200 == 0L) {
                            val bytes = link.nextTxFrame(nowNanos)
                            if (bytes != null) {
                                sent += requireNotNull(CommandFrame.decode(bytes))
                                treadmill.receive(bytes)
                            }
                        }
                        if (ms == 2_000L) treadmill.pressStart()
                        if (ms % 20 == 0L) Thread.sleep(0, 200_000)
                    }
                } catch (t: Throwable) {
                    errors += t
                } finally {
                    done.set(true)
                }
            }
            val start = CountDownLatch(1)
            val controllers = (0 until 4).map { id ->
                Thread {
                    val random = Random(round * 10 + id)
                    try {
                        start.await()
                        var ops = 0
                        while (!done.get()) {
                            ops++
                            val s = sources.random(random)
                            when (random.nextInt(9)) {
                                0 -> link.start(s, random.nextInt(0, 300), random.nextInt(0, 16))
                                1 -> link.setSpeed(s, random.nextInt(0, 300))
                                2 -> link.setIncline(s, random.nextInt(0, 16))
                                3 -> link.release(s)
                                4 -> link.resume(s)
                                5 -> if (random.nextInt(50) == 0) link.onTransportError()
                                6 -> link.snapshot(clock.get())
                                // Закриття — у кінці раунду, щоб до того лінк встиг покерувати.
                                7 -> if (clock.get() > CLOSE_AFTER_NANOS && random.nextInt(50) == 0) link.prepareForUpdate()
                                else -> if (clock.get() > CLOSE_AFTER_NANOS && random.nextInt(50) == 0) link.close()
                            }
                            if (ops % 2 == 0) Thread.sleep(1)
                        }
                    } catch (t: Throwable) {
                        errors += t
                    }
                }
            }
            io.start()
            controllers.forEach { it.start() }
            start.countDown()
            io.join(TimeUnit.SECONDS.toMillis(60))
            done.set(true)
            controllers.forEach { it.join(TimeUnit.SECONDS.toMillis(10)) }
            assertEquals(emptyList(), errors.toList(), "раунд $round: винятки в потоках")
            assertEquals(0, sent.count { it.command == CommandCode.STOP }, "раунд $round: STOP у гонці")
            totalCommands += sent.count { it.command != CommandCode.NONE }
        }
        assertTrue(totalCommands > RACE_ROUNDS * 4, "гонка справді керувала доріжкою: $totalCommands команд")
    }

    private companion object {
        const val SCENARIOS = 60
        const val STEPS = 60
        const val RACE_ROUNDS = 5
        const val RACE_VIRTUAL_MS = 60_000L
        const val CLOSE_AFTER_NANOS = 50_000L * 1_000_000
    }
}
