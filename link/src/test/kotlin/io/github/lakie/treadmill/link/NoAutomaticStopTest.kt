package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.protocol.CommandCode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Інваріант безпеки (ADR 0001, Р1): жоден шлях коду не шле STOP без явного виклику
 * `stop()` людиною. Випадкові сценарії з усім, крім `stop()`: старти, команди, кнопки,
 * обриви кабелю, ключ, зникнення джерел, тайм-аути, prepareForUpdate, close.
 */
class NoAutomaticStopTest {
    private val policy = object : ExternalPolicy {
        override fun canControl(packageName: String) = true
        override fun canStart(packageName: String) = true
    }

    @Test
    fun `no STOP frame is ever sent without an explicit stop call`() {
        var commandsSent = 0
        var startsCompleted = 0
        repeat(SCENARIOS) { seed ->
            val random = Random(seed)
            val sim = Sim(TreadmillLink(policy = policy))
            val sources = listOf(ControlSource.LocalUi, ControlSource.Program, ControlSource.External("com.kinomap"))
            repeat(STEPS) {
                when (random.nextInt(16)) {
                    0 -> sim.link.start(sources.random(random), random.nextInt(0, 300), random.nextInt(-2, 20))
                    1 -> sim.link.setSpeed(sources.random(random), random.nextInt(0, 300))
                    2 -> sim.link.setIncline(sources.random(random), random.nextInt(-2, 20))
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
            if (random.nextBoolean()) sim.link.close()
            sim.run(5_000)
            assertEquals(0, sim.sent.count { it.command == CommandCode.STOP }, "сценарій $seed надіслав STOP")
            commandsSent += sim.sent.count { it.command != CommandCode.NONE }
            if (sim.sent.any { it.command == CommandCode.SET_SPEED }) startsCompleted++
        }
        // Сценарії справді керують доріжкою, а не лише простоюють.
        assertTrue(commandsSent > SCENARIOS * 2, "команд: $commandsSent")
        assertTrue(startsCompleted > SCENARIOS / 4, "сценаріїв із SET_SPEED: $startsCompleted")
    }

    private companion object {
        const val SCENARIOS = 60
        const val STEPS = 60
    }
}
