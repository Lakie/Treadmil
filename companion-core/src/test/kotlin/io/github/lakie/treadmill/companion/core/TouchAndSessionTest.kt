package io.github.lakie.treadmill.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TouchAndSessionTest {
    @Test
    fun `letterbox - 1280x720 stream in the 1520x868 central window`() {
        val r = Letterbox.fit(1520, 868, 1280, 720)
        assertEquals(0f, r.left)
        assertEquals(1520f, r.width)
        assertEquals(855f, r.height)
        assertEquals(6.5f, r.top)
        val pillar = Letterbox.fit(1000, 1000, 1280, 720)
        assertEquals(0f, pillar.left)
        assertEquals(1000f, pillar.width)
        assertEquals(Letterbox.fit(0, 10, 1, 1), ContentRect(0f, 0f, 0f, 0f))
        assertEquals(ContentRect(0f, 0f, 10f, 20f), Letterbox.fit(10, 20, 0, 0))
    }

    @Test
    fun `touch normalisation with bars and clamping`() {
        val r = Letterbox.fit(1520, 868, 1280, 720)
        assertEquals(0 to 0, TouchMapper.normalize(0f, 6.5f, r))
        assertEquals(65535 to 65535, TouchMapper.normalize(1520f, 861.5f, r))
        assertEquals(32768 to 32768, TouchMapper.normalize(760f, 434f, r))
        assertEquals(0 to 0, TouchMapper.normalize(-50f, 0f, r)) // on the top bar: clamped
        assertFalse(TouchMapper.isInside(10f, 2f, r))
        assertTrue(TouchMapper.isInside(10f, 10f, r))
        assertNull(TouchMapper.normalize(1f, 1f, ContentRect(0f, 0f, 0f, 0f)))
    }

    @Test
    fun `throttle - set changes immediately, moves at most every 16 ms`() {
        val t = TouchThrottle(16)
        val down = listOf(TouchPointer(0, 1, 1))
        assertEquals(down, t.offer(down, 0))
        assertNull(t.offer(down, 1)) // same frame
        val move1 = listOf(TouchPointer(0, 2, 2))
        assertNull(t.offer(move1, 5))
        assertEquals(11, t.delayUntilDueMs(5))
        assertNull(t.poll(10))
        assertEquals(move1, t.poll(16))
        assertEquals(-1, t.delayUntilDueMs(16))
        val second = listOf(TouchPointer(0, 2, 2), TouchPointer(1, 9, 9))
        assertEquals(second, t.offer(second, 17)) // new finger: no wait
        assertEquals(emptyList(), t.offer(emptyList(), 18)) // all up: no wait
    }

    @Test
    fun `link health`() {
        val h = LinkHealth(1500, 3000)
        assertEquals(LinkState.LOST, h.state(0))
        h.onConnected(0)
        assertEquals(LinkState.CONNECTING, h.state(100))
        h.onServerLine(200)
        assertEquals(LinkState.CONNECTED, h.state(1600))
        assertEquals(LinkState.STALE, h.state(1800))
        assertEquals(LinkState.LOST, h.state(3300))
        h.onDisconnected()
        assertEquals(LinkState.LOST, h.state(3300))
        h.onConnected(4000)
        assertEquals(LinkState.LOST, h.state(7100)) // never answered
    }

    @Test
    fun `backoff`() {
        val b = ReconnectBackoff(250, 5000)
        assertEquals(listOf(250L, 500L, 1000L, 2000L, 4000L, 5000L, 5000L), List(7) { b.nextDelayMs() })
        b.reset()
        assertEquals(250L, b.nextDelayMs())
    }

    @Test
    fun `audio route - console plays only after the Pi confirmed`() {
        val c = AudioRouteController()
        assertFalse(c.consolePlaybackEnabled) // not connected
        assertNull(c.setDesired(AudioRoute.CONSOLE))
        assertNull(c.onHello(AudioRoute.CONSOLE))
        assertTrue(c.consolePlaybackEnabled)

        assertEquals(AudioRoute.COMPANION_BT, c.setDesired(AudioRoute.COMPANION_BT))
        c.onRequestSent(7, AudioRoute.COMPANION_BT)
        assertTrue(c.consolePlaybackEnabled, "console keeps playing until the ack")
        assertFalse(c.onAck(ServerMessage.Ack(6, true, null, AudioRoute.COMPANION_BT))) // other id
        assertTrue(c.onAck(ServerMessage.Ack(7, true, null, AudioRoute.COMPANION_BT)))
        assertFalse(c.consolePlaybackEnabled)

        // Pi lost BT and reverted by itself
        c.onState(AudioRoute.CONSOLE)
        assertTrue(c.consolePlaybackEnabled)
        assertEquals(AudioRoute.CONSOLE, c.desired)
    }

    @Test
    fun `audio route - refusal keeps console and records the error`() {
        val c = AudioRouteController()
        c.onHello(AudioRoute.CONSOLE)
        c.setDesired(AudioRoute.COMPANION_BT)
        c.onRequestSent(1, AudioRoute.COMPANION_BT)
        c.onAck(ServerMessage.Ack(1, false, "no_bt_sink", AudioRoute.CONSOLE))
        assertTrue(c.consolePlaybackEnabled)
        assertEquals("no_bt_sink", c.lastError)
        assertEquals(AudioRoute.CONSOLE, c.desired)
    }

    @Test
    fun `audio route - BT wish is re-requested after reconnect`() {
        val c = AudioRouteController(AudioRoute.COMPANION_BT)
        assertEquals(AudioRoute.COMPANION_BT, c.onHello(AudioRoute.CONSOLE))
        c.onRequestSent(1, AudioRoute.COMPANION_BT)
        c.onDisconnected()
        assertFalse(c.consolePlaybackEnabled)
        assertEquals(AudioRoute.COMPANION_BT, c.onHello(AudioRoute.CONSOLE))
    }

    @Test
    fun `audio clock maps track position to PTS`() {
        val clock = AudioClock(48_000)
        assertNull(clock.ptsAtFrame(0))
        clock.onWrite(1_000_000, 960) // 20 ms
        clock.onWrite(1_020_000, 960)
        assertEquals(1_000_000L, clock.ptsAtFrame(0))
        assertEquals(1_010_000L, clock.ptsAtFrame(480))
        assertEquals(1_030_000L, clock.ptsAtFrame(1440))
        assertEquals(40_000L, clock.bufferedUs(0))
        assertEquals(0L, clock.bufferedUs(5000))
        clock.reset()
        assertNull(clock.ptsAtFrame(0))
    }

    @Test
    fun `av sync`() {
        val s = AvSync(maxLateUs = 80_000, maxEarlyUs = 500_000)
        assertEquals(AvSync.Decision.Render(5), s.decide(123, 5)) // no audio clock: now
        s.onAudioClock(ptsUs = 1_000_000, atNanos = 0)
        // at t = 10 ms the audible PTS is 1_010_000
        assertEquals(AvSync.Decision.Render(10_000_000 + 40_000_000), s.decide(1_050_000, 10_000_000))
        assertEquals(AvSync.Decision.Render(10_000_000), s.decide(1_000_000, 10_000_000)) // slightly late: now
        assertIs<AvSync.Decision.Drop>(s.decide(900_000, 10_000_000))
        assertEquals(AvSync.Decision.Render(10_000_000), s.decide(3_000_000, 10_000_000)) // absurd lead
        s.clearAudioClock()
        assertFalse(s.hasAudioClock)
    }

    @Test
    fun `rate meter`() {
        val m = RateMeter(1000)
        repeat(30) { m.add(it * 33L) }
        assertEquals(30.0, m.perSecond(990))
        assertEquals(0.0, m.perSecond(5000))
    }
}
