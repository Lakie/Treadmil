package io.github.lakie.treadmill.link

import io.github.lakie.treadmill.emulator.VirtualTreadmill
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.Protocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Доопрацювання етапу 1: зауваження Судді до `:link`. */
class ReworkTest {
    private val ms = 1_000_000L

    @Test
    fun `keypad preset event during the countdown aborts the sequence, no SET_SPEED is sent`() {
        val sim = Sim(treadmill = VirtualTreadmill(config = VirtualTreadmill.Config(buttonEvents = true)))
        sim.run(500)
        assertEquals(CommandResult.ACCEPTED, sim.link.start(ControlSource.Program, 60))
        assertTrue(sim.runUntil(3_000) { it.startSequence.phase == StartPhase.COUNTDOWN })
        sim.treadmill.pressSpeedPreset(50)
        sim.run(6_000)
        assertEquals(StartPhase.ABORTED, sim.snapshot().startSequence.phase)
        assertEquals(AbortReason.KEYPAD, sim.snapshot().startSequence.abortReason)
        assertEquals(0, sim.sent.count { it.command == CommandCode.SET_SPEED })
        assertTrue(sim.snapshot().automaticPaused)
    }

    @Test
    fun `STOP is repeated once only when the keypad does not answer with 02 or 63`() {
        val sim = Sim()
        sim.run(500)
        sim.treadmill.pressStart()
        assertTrue(sim.runUntil(6_000) { it.motion == Motion.MOVING })
        sim.cableConnected = false // клавіатура не чує — луни немає
        assertEquals(CommandResult.ACCEPTED, sim.link.stop(ControlSource.LocalUi))
        sim.run(3_000)
        assertEquals(2, sim.stopFramesSent(), "1 кадр + 1 повтор без луни")
        assertTrue(sim.sent.zipWithNext().none { (a, b) -> a.command == CommandCode.STOP && b.command == CommandCode.STOP }, "не підряд")
    }

    private fun movingFrame(speed: Int, second: Int): ByteArray = ByteArray(Protocol.STATUS_FRAME_LENGTH).also {
        it[0] = Protocol.HEADER.toByte()
        it[3] = speed.toByte()
        it[12] = (second % 60).toByte()
        it[11] = (second / 60).toByte()
        it[15] = Protocol.xor(it, 0, 15).toByte()
    }

    @Test
    fun `a single anomalous frame does not count as a keypad change, two do`() {
        val link = TreadmillLink()
        var t = 0L
        fun feed(speed: Int, n: Int = 1) = repeat(n) {
            t += 120 * ms
            val f = movingFrame(speed, (t / 1_000_000_000L).toInt() + 1)
            link.onBytes(f, 0, f.size, t)
        }
        feed(50, 10)
        assertEquals(CommandResult.ACCEPTED, link.setSpeed(ControlSource.Program, 60))
        feed(90) // хибний кадр
        assertEquals(CommandCode.NONE.code, requireNotNull(io.github.lakie.treadmill.protocol.CommandFrame.decode(link.nextTxFrame(t)!!)).commandCode, "поки підозра — команди руху не йдуть")
        feed(50)
        assertFalse(link.snapshot(t).automaticPaused, "одиночний кадр проігноровано")
        assertEquals(CommandCode.SET_SPEED, io.github.lakie.treadmill.protocol.CommandFrame.decode(link.nextTxFrame(t)!!)?.command)
        feed(80, 2) // справжня кнопка
        assertTrue(link.snapshot(t).automaticPaused)
    }

    @Test
    fun `listeners run outside the lock - a listener may wait for another thread that uses the link`() {
        val link = TreadmillLink()
        var finished = true
        link.addListener {
            val other = Thread { link.snapshot(0) }
            other.start()
            other.join(1_000)
            if (other.isAlive) finished = false
        }
        val f = movingFrame(0, 0)
        link.onBytes(f, 0, f.size, 120 * ms)
        assertTrue(finished, "дедлок: слухач викликаний під замком")
    }
}
