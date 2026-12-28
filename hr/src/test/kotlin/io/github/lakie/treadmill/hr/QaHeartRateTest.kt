package io.github.lakie.treadmill.hr

import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * QA (Ламайло): пульсометр. Власний оракул 0x2A37 за специфікацією Bluetooth SIG (усі 32 комбінації
 * значущих прапорців, uint8/uint16, енергія, RR, обрізання на кожному байті), вибір джерела на межах
 * свіжості й діапазону, backoff і автомат з'єднання під випадковими подіями GATT — інваріанти
 * «одне з'єднання», «одна операція», «Close перед Connect», «лише дії GATT».
 */
class QaHeartRateTest {
    // ------------------------------------------------------------------ 0x2A37: оракул

    private data class Spec(val bpm: Int, val contact: SensorContact, val energy: Int?, val rr: List<Int>)

    /** Збирає кадр за специфікацією й рахує, що з нього має вийти. */
    private fun frame(flags: Int, bpm: Int, energy: Int, rrRaw: List<Int>): Pair<ByteArray, Spec> {
        val out = ArrayList<Int>()
        out += flags
        if (flags and 0x01 != 0) {
            out += bpm and 0xFF
            out += bpm shr 8
        } else {
            out += bpm and 0xFF
        }
        if (flags and 0x08 != 0) {
            out += energy and 0xFF
            out += energy shr 8
        }
        if (flags and 0x10 != 0) rrRaw.forEach {
            out += it and 0xFF
            out += it shr 8
        }
        val contact = when ((flags shr 1) and 3) {
            2 -> SensorContact.NOT_DETECTED
            3 -> SensorContact.DETECTED
            else -> SensorContact.NOT_SUPPORTED
        }
        val value = if (flags and 0x01 != 0) bpm else bpm and 0xFF
        val spec = Spec(value, contact, if (flags and 0x08 != 0) energy else null, if (flags and 0x10 != 0) rrRaw.map { (it * 1000.0 / 1024).roundToInt() } else emptyList())
        return ByteArray(out.size) { out[it].toByte() } to spec
    }

    private fun HrMeasurement.spec() = Spec(bpm, contact, energyKj, rrMs)

    @Test
    fun `all flag combinations, uint16 values and RR lists match the SIG layout, reserved bits ignored`() {
        val rnd = Random(2037)
        repeat(4_000) {
            val flags = rnd.nextInt(0, 32) or (rnd.nextInt(0, 8) shl 5) // біти 5–7 — зарезервовані
            val bpm = if (flags and 1 != 0) rnd.nextInt(0, 65_536) else rnd.nextInt(0, 256)
            val rr = List(rnd.nextInt(0, 9)) { rnd.nextInt(0, 65_536) }
            val (bytes, spec) = frame(flags, bpm, rnd.nextInt(0, 65_536), rr)
            assertEquals(spec, assertNotNull(HeartRateParser.parse(bytes), "flags=${flags.toString(2)}").spec(), "flags=${flags.toString(2)}")
        }
        // Конкретні значення: 0x0100 у uint16 — 256, а не 0 чи 1; RR 1024 = 1000 мс, 512 = 500 мс.
        assertEquals(256, HeartRateParser.parse(byteArrayOf(0x01, 0x00, 0x01))!!.bpm)
        assertEquals(listOf(1000, 500, 0), HeartRateParser.parse(byteArrayOf(0x10, 60, 0x00, 0x04, 0x00, 0x02, 0x00, 0x00))!!.rrMs)
    }

    @Test
    fun `every truncation - bpm or energy cut gives null, an RR cut keeps the whole pairs before it`() {
        val rnd = Random(35)
        repeat(600) {
            val flags = rnd.nextInt(0, 32)
            val rr = List(rnd.nextInt(0, 5)) { rnd.nextInt(0, 65_536) }
            val (full, _) = frame(flags, rnd.nextInt(0, if (flags and 1 != 0) 65_536 else 256), rnd.nextInt(0, 65_536), rr)
            val head = 1 + (if (flags and 1 != 0) 2 else 1) + (if (flags and 8 != 0) 2 else 0)
            for (len in 0 until full.size) {
                val cut = full.copyOf(len)
                val r = HeartRateParser.parse(cut)
                if (len < head) {
                    assertNull(r, "довжина $len < заголовка $head, flags=${flags.toString(2)}")
                } else {
                    val got = assertNotNull(r, "довжина $len ≥ заголовка $head")
                    val pairs = if (flags and 0x10 != 0) (len - head) / 2 else 0
                    assertEquals(rr.take(pairs).map { (it * 1000.0 / 1024).roundToInt() }, got.rrMs, "RR до обрізання")
                }
            }
        }
    }

    @Test
    fun `parser does not judge the value - 0 and 300 pass through, the selector rejects them`() {
        val zero = HeartRateParser.parse(byteArrayOf(0x06, 0))!!
        val high = HeartRateParser.parse(byteArrayOf(0x07, 0x2C, 0x01))!!
        assertEquals(0, zero.bpm)
        assertEquals(300, high.bpm)
        for (bpm in listOf(0, 29, 241, 300)) {
            val c = HrSourceSelector.choose(0, HrReading(bpm, 1_000, SensorContact.DETECTED), true, 1_000)
            assertEquals(HrChoice(0, HrSource.NONE, false), c, "BLE $bpm уд/хв не показується")
        }
        for (bpm in listOf(30, 240)) assertEquals(HrSource.BLE, HrSourceSelector.choose(0, HrReading(bpm, 1_000), true, 1_000).source)
    }

    @Test
    fun `battery - only 0 to 100, anything else or empty is unknown`() {
        for (v in 0..255) assertEquals(if (v <= 100) v else null, HeartRateParser.parseBattery(byteArrayOf(v.toByte(), 99)))
        assertNull(HeartRateParser.parseBattery(ByteArray(0)))
    }

    // ------------------------------------------------------------------ Вибір джерела

    @Test
    fun `freshness edges - 5000 ms is fresh, 5001 is stale, a reading from the future is stale, no contact is stale`() {
        val r = HrReading(120, 10_000, SensorContact.DETECTED)
        assertEquals(HrSource.BLE, HrSourceSelector.choose(95, r, true, 15_000).source)
        assertEquals(HrChoice(95, HrSource.HANDRAIL, fallback = true), HrSourceSelector.choose(95, r, true, 15_001))
        assertEquals(HrChoice(95, HrSource.HANDRAIL, fallback = true), HrSourceSelector.choose(95, r, true, 9_999), "час із майбутнього")
        assertEquals(HrChoice(95, HrSource.HANDRAIL, fallback = true), HrSourceSelector.choose(95, r.copy(contact = SensorContact.NOT_DETECTED), true, 10_000))
        assertEquals(HrSource.BLE, HrSourceSelector.choose(95, r.copy(contact = SensorContact.NOT_SUPPORTED), true, 10_000).source)
        // Датчика не вибрано — поручні без позначки fallback; нічого — 0, NONE.
        assertEquals(HrChoice(95, HrSource.HANDRAIL, fallback = false), HrSourceSelector.choose(95, null, false, 10_000))
        assertEquals(HrChoice(0, HrSource.NONE, false), HrSourceSelector.choose(0, r, true, 99_999))
    }

    @Test
    fun `selector oracle over a grid - never shows a stale or out-of-range BLE value as current`() {
        for (age in listOf(-1L, 0L, 1L, 4_999L, 5_000L, 5_001L, 60_000L)) for (bpm in listOf(0, 29, 30, 120, 240, 241)) for (contact in SensorContact.entries) for (hand in listOf(0, 88)) for (cfg in listOf(false, true)) {
            val now = 100_000L
            val c = HrSourceSelector.choose(hand, HrReading(bpm, now - age, contact), cfg, now)
            val bleOk = age in 0..5_000 && bpm in 30..240 && contact != SensorContact.NOT_DETECTED
            val want = when {
                bleOk -> HrChoice(bpm, HrSource.BLE, false)
                hand > 0 -> HrChoice(hand, HrSource.HANDRAIL, cfg)
                else -> HrChoice(0, HrSource.NONE, false)
            }
            assertEquals(want, c, "age=$age bpm=$bpm $contact hand=$hand cfg=$cfg")
        }
    }

    // ------------------------------------------------------------------ Backoff

    @Test
    fun `backoff - doubling to the cap, jitter only shortens by at most 20 percent, never below half the initial delay`() {
        for (r in listOf(0.0, 0.5, 1.0, -3.0, 7.0)) {
            val b = Backoff(random = { r })
            val got = List(12) { b.next() }
            val base = listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000, 60_000, 60_000, 60_000, 60_000)
            got.zip(base).forEach { (g, bs) ->
                assertTrue(g <= bs && g >= (bs * 0.8).toLong(), "r=$r: $g при базі $bs")
            }
            assertEquals(12, b.attempts)
            b.reset()
            assertEquals(0, b.attempts)
            assertTrue(b.next() <= 1_000)
        }
        // 1000 спроб: зсув не переповнюється, межа тримається.
        val b = Backoff(random = { 0.0 })
        repeat(1_000) { b.next() }
        assertEquals(60_000, b.next())
        // Малий initial: нижня межа initial/2.
        assertEquals(50, Backoff(initialMs = 100, jitter = 0.9, random = { 1.0 }).next())
    }

    // ------------------------------------------------------------------ Автомат з'єднання

    private class Clock(var now: Long = 1_000_000)

    @Test
    fun `status 133 - two quick retries of 500 ms, then the normal backoff, success resets both`() {
        val clk = Clock()
        val c = HrConnection({ clk.now }, Backoff(random = { 0.0 }))
        c.setSensor("AA:BB")
        fun fail133() = c.onConnectionState(false, HrConnection.GATT_ERROR).also { c.onRetryDue() }
        val delays = List(5) { (fail133()[1] as HrAction.ScheduleRetry).delayMs }
        assertEquals(listOf(500L, 500L, 1_000L, 2_000L, 4_000L), delays)
        // Успіх — скидає лічильник 133 і backoff.
        connectReady(c)
        assertEquals(SensorLink.CONNECTED, c.link)
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(500)), c.onConnectionState(false, 133))
        // 133 з «під'єднано» (connected=true, status≠0) — теж помилка з тим самим правилом.
        c.onRetryDue()
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(500)), c.onConnectionState(true, 133))
        c.onRetryDue()
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(1_000)), c.onConnectionState(true, 133))
    }

    private fun connectReady(c: HrConnection) {
        c.onConnectionState(true, 0)
        c.onServices(ok = true, hasHeartRate = true, hasBattery = false)
        c.onOpDone(HrAction.Subscribe, true)
    }

    /**
     * Випадкові (зокрема запізнілі й недоречні) події GATT, Bluetooth, таймери. Інваріанти:
     * - між двома Connect завжди є Close (одне з'єднання за раз), Connect — лише з адресою й увімкненим BT;
     * - нова операція (Discover/Subscribe/ReadBattery/ReadRssi) — лише коли попередню завершено;
     * - ScheduleRetry ∈ [250, 60000] мс; дії — лише з переліку HrAction (жодних команд доріжці).
     */
    @Test
    fun `random GATT storms keep one connection, one operation at a time and sane retry delays`() {
        val ops = setOf<HrAction>(HrAction.Discover, HrAction.Subscribe, HrAction.ReadBattery, HrAction.ReadRssi)
        repeat(300) { seed ->
            val rnd = Random(seed)
            val clk = Clock()
            val c = HrConnection({ clk.now }, Backoff(random = { rnd.nextDouble() }))
            var open = false // є незакрите з'єднання (Connect без Close)
            var outstanding: HrAction? = null
            var bt = true
            var addr: String? = null
            val trace = ArrayList<String>()
            fun apply(label: String, actions: List<HrAction>) {
                trace += "$label → $actions"
                for (a in actions) {
                    when (a) {
                        HrAction.Connect -> {
                            if (open) fail("Connect без Close (seed $seed):\n${trace.takeLast(12).joinToString("\n")}")
                            if (addr == null || !bt) fail("Connect без адреси чи з вимкненим BT (seed $seed):\n${trace.takeLast(12).joinToString("\n")}")
                            open = true
                            outstanding = null
                        }
                        HrAction.Close -> {
                            open = false
                            outstanding = null
                        }
                        in ops -> {
                            if (outstanding != null) fail("операція $a поверх $outstanding (seed $seed):\n${trace.takeLast(12).joinToString("\n")}")
                            outstanding = a
                        }
                        is HrAction.ScheduleRetry -> assertTrue(a.delayMs in 250..60_000, "затримка ${a.delayMs}")
                        HrAction.CancelRetry -> Unit
                        else -> fail("невідома дія $a")
                    }
                }
                assertEquals(outstanding, c.pending, "pending автомата = наша незавершена операція (seed $seed, $label)")
            }
            repeat(400) {
                clk.now += rnd.nextLong(0, 6_000)
                when (rnd.nextInt(14)) {
                    0 -> {
                        addr = if (rnd.nextInt(4) == 0) null else listOf("A", "B")[rnd.nextInt(2)]
                        apply("setSensor($addr)", c.setSensor(addr))
                    }
                    1 -> {
                        bt = rnd.nextBoolean()
                        apply("bt($bt)", c.onBluetooth(bt))
                    }
                    2, 3 -> {
                        val connected = rnd.nextBoolean()
                        val st = listOf(0, 0, 8, 133, 19)[rnd.nextInt(5)]
                        apply("state($connected,$st)", c.onConnectionState(connected, st))
                    }
                    4 -> {
                        if (outstanding == HrAction.Discover) outstanding = null // відповідь на нашу операцію
                        apply("services", c.onServices(rnd.nextInt(5) != 0, rnd.nextInt(5) != 0, rnd.nextBoolean()))
                    }
                    5, 6 -> {
                        val op = outstanding?.takeIf { rnd.nextInt(4) != 0 } ?: ops.random(rnd)
                        if (op != HrAction.Discover) {
                            if (op == outstanding) outstanding = null
                            apply("done($op)", c.onOpDone(op, rnd.nextInt(6) != 0))
                        }
                    }
                    7 -> c.onMeasurement(HrMeasurement(rnd.nextInt(40, 200), SensorContact.DETECTED, null, emptyList()))
                    8 -> apply("retryDue", c.onRetryDue())
                    9 -> apply("kick", c.kick())
                    else -> apply("check", c.check())
                }
                if (addr == null) assertEquals(SensorLink.OFF, c.link)
                if (addr != null && !bt) assertEquals(SensorLink.BLUETOOTH_OFF, c.link)
            }
        }
    }

    @Test
    fun `measurement during the 5 s freshness window then silence - stale after 5 s, reconnect after 20 s`() {
        val clk = Clock()
        val c = HrConnection({ clk.now }, Backoff(random = { 0.0 }))
        c.setSensor("AA")
        connectReady(c)
        c.onMeasurement(HrMeasurement(130, SensorContact.DETECTED, null, emptyList()))
        val r = c.reading!!
        clk.now += 5_000
        assertEquals(HrSource.BLE, HrSourceSelector.choose(100, r, true, clk.now).source)
        clk.now += 1
        assertEquals(HrChoice(100, HrSource.HANDRAIL, true), HrSourceSelector.choose(100, r, true, clk.now))
        clk.now += 14_999 - 1
        assertTrue(c.check().none { it == HrAction.Close }, "до 20 с тиші — ще не розрив")
        clk.now += 2
        assertEquals(HrAction.Close, c.check().first())
        assertEquals(SensorLink.RECONNECTING, c.link)
    }
}
