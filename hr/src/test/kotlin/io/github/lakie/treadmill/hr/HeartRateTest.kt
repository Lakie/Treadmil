package io.github.lakie.treadmill.hr

import io.github.lakie.treadmill.console.ProgramEngine
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeartRateTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    // ---- 0x2A37

    @Test
    fun uint8WithoutExtras() {
        val m = HeartRateParser.parse(bytes(0x00, 72))!!
        assertEquals(72, m.bpm)
        assertEquals(SensorContact.NOT_SUPPORTED, m.contact)
        assertNull(m.energyKj)
        assertEquals(emptyList(), m.rrMs)
        assertEquals(255, HeartRateParser.parse(bytes(0x00, 0xFF))!!.bpm, "uint8 без знака")
    }

    @Test
    fun uint16Value() {
        assertEquals(300, HeartRateParser.parse(bytes(0x01, 0x2C, 0x01))!!.bpm)
        assertEquals(65, HeartRateParser.parse(bytes(0x01, 65, 0))!!.bpm)
    }

    @Test
    fun contactBits() {
        assertEquals(SensorContact.NOT_SUPPORTED, HeartRateParser.parse(bytes(0x02, 70))!!.contact, "біт 1 без біта 2 — не підтримується")
        assertEquals(SensorContact.NOT_DETECTED, HeartRateParser.parse(bytes(0x04, 70))!!.contact)
        assertEquals(SensorContact.DETECTED, HeartRateParser.parse(bytes(0x06, 70))!!.contact)
    }

    @Test
    fun energyAndRrIntervals() {
        // uint16 пульс, контакт, енергія 0x0102 кДж, два RR: 1024 (= 1000 мс) і 512 (= 500 мс).
        val m = HeartRateParser.parse(bytes(0x1F, 80, 0, 0x02, 0x01, 0x00, 0x04, 0x00, 0x02))!!
        assertEquals(80, m.bpm)
        assertEquals(SensorContact.DETECTED, m.contact)
        assertEquals(0x0102, m.energyKj)
        assertEquals(listOf(1000, 500), m.rrMs)
        // RR без енергії, uint8; 870/1024 с = 849.6 мс → 850; непарний хвіст ігнорується.
        val r = HeartRateParser.parse(bytes(0x10, 66, 0x66, 0x03, 0x99))!!
        assertEquals(66, r.bpm)
        assertEquals(listOf(850), r.rrMs)
        assertNull(r.energyKj)
    }

    @Test
    fun truncatedFramesAreRejected() {
        assertNull(HeartRateParser.parse(ByteArray(0)))
        assertNull(HeartRateParser.parse(bytes(0x00)))
        assertNull(HeartRateParser.parse(bytes(0x01, 70)))
        assertNull(HeartRateParser.parse(bytes(0x08, 70, 1)))
        assertEquals(emptyList(), HeartRateParser.parse(bytes(0x10, 70))!!.rrMs, "прапорець RR без даних — без інтервалів")
    }

    @Test
    fun battery() {
        assertEquals(87, HeartRateParser.parseBattery(bytes(87)))
        assertEquals(100, HeartRateParser.parseBattery(bytes(100)))
        assertNull(HeartRateParser.parseBattery(bytes(0xFF)))
        assertNull(HeartRateParser.parseBattery(ByteArray(0)))
    }

    // ---- Вибір джерела і свіжість

    @Test
    fun freshnessMatchesTheProgramEngine() {
        assertEquals(ProgramEngine.HR_STALE_MS, HrSourceSelector.FRESH_MS)
    }

    @Test
    fun bleWinsWhenFreshHandrailOtherwise() {
        val ble = HrReading(120, atMs = 10_000, contact = SensorContact.DETECTED)
        assertEquals(HrChoice(120, HrSource.BLE, false), HrSourceSelector.choose(95, ble, true, 10_000))
        assertEquals(HrChoice(120, HrSource.BLE, false), HrSourceSelector.choose(95, ble, true, 15_000), "рівно 5 с — ще свіжий")
        assertEquals(HrChoice(95, HrSource.HANDRAIL, true), HrSourceSelector.choose(95, ble, true, 15_001), "застарів — поручні з позначкою")
        assertEquals(HrChoice(0, HrSource.NONE, false), HrSourceSelector.choose(0, ble, true, 15_001), "застарілий BLE не показується як поточний")
        assertEquals(HrChoice(95, HrSource.HANDRAIL, false), HrSourceSelector.choose(95, null, false, 0), "без пульсометра — поручні без позначки")
    }

    @Test
    fun badBleReadingsFallBack() {
        assertEquals(HrSource.HANDRAIL, HrSourceSelector.choose(90, HrReading(110, 0, SensorContact.NOT_DETECTED), true, 0).source, "немає контакту")
        assertEquals(HrSource.HANDRAIL, HrSourceSelector.choose(90, HrReading(0, 0), true, 0).source, "0 уд/хв")
        assertEquals(HrSource.HANDRAIL, HrSourceSelector.choose(90, HrReading(300, 0), true, 0).source, "поза межами")
        assertEquals(HrSource.HANDRAIL, HrSourceSelector.choose(90, HrReading(110, 5_000), true, 0).source, "час з майбутнього")
        assertEquals(HrSource.BLE, HrSourceSelector.choose(90, HrReading(110, 0, SensorContact.NOT_SUPPORTED), true, 0).source)
    }

    @Test
    fun signalLevels() {
        assertEquals(0, SignalLevel.of(null))
        assertEquals(3, SignalLevel.of(-60))
        assertEquals(2, SignalLevel.of(-80))
        assertEquals(1, SignalLevel.of(-95))
    }

    // ---- Backoff

    @Test
    fun backoffDoublesUpToTheCapAndResets() {
        val b = Backoff(jitter = 0.0)
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000), (1..8).map { b.next() })
        b.reset()
        assertEquals(1_000, b.next())
        val j = Backoff(jitter = 0.2, random = { 1.0 })
        assertEquals(800, j.next(), "джитер лише зменшує")
    }

    // ---- Автомат з'єднання

    private var now = 0L
    private fun conn() = HrConnection({ now }, Backoff(jitter = 0.0))

    private fun HrConnection.ready(): HrConnection {
        assertEquals(listOf(HrAction.CancelRetry, HrAction.Connect), setSensor("AA:BB"))
        assertEquals(SensorLink.CONNECTING, link)
        assertEquals(listOf(HrAction.Discover), onConnectionState(true, 0))
        assertEquals(listOf(HrAction.Subscribe), onServices(ok = true, hasHeartRate = true, hasBattery = true))
        assertEquals(listOf(HrAction.ReadBattery), onOpDone(HrAction.Subscribe, true), "операції по одній: батарея після notify")
        assertEquals(SensorLink.CONNECTED, link)
        assertEquals(emptyList(), onOpDone(HrAction.ReadBattery, true))
        onBattery(64)
        return this
    }

    @Test
    fun happyPathAndMeasurements() {
        val c = conn().ready()
        assertEquals(64, c.batteryPercent)
        now = 1_000
        c.onMeasurement(HrMeasurement(101, SensorContact.DETECTED, null, emptyList()))
        assertEquals(HrReading(101, 1_000, SensorContact.DETECTED), c.reading)
        // Періодичний RSSI — теж через чергу.
        now = 5_000
        assertEquals(listOf(HrAction.ReadRssi), c.check())
        assertEquals(emptyList(), c.check(), "поки RSSI в дорозі — нічого нового")
        c.onRssi(-66)
        c.onOpDone(HrAction.ReadRssi, true)
        assertEquals(-66, c.rssi)
    }

    @Test
    fun disconnectClosesThenRetriesWithBackoff() {
        val c = conn().ready()
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(1_000)), c.onConnectionState(false, 8))
        assertEquals(SensorLink.RECONNECTING, c.link)
        assertEquals(listOf(HrAction.Connect), c.onRetryDue())
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(2_000)), c.onConnectionState(false, 62))
        assertEquals(listOf(HrAction.Connect), c.onRetryDue())
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(4_000)), c.onConnectionState(false, 8))
        // Вдале під'єднання скидає backoff.
        c.onRetryDue()
        c.onConnectionState(true, 0)
        c.onServices(true, true, false)
        c.onOpDone(HrAction.Subscribe, true)
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(1_000)), c.onConnectionState(false, 8))
        // Пізня подія від закритого з'єднання — ігнорується.
        assertEquals(emptyList(), c.onConnectionState(false, 8))
        assertEquals(emptyList(), c.onConnectionState(true, 0))
    }

    @Test
    fun status133RetriesQuicklyTwiceThenBacksOff() {
        val c = conn()
        c.setSensor("AA:BB")
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(500)), c.onConnectionState(false, 133))
        c.onRetryDue()
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(500)), c.onConnectionState(false, 133))
        c.onRetryDue()
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(1_000)), c.onConnectionState(false, 133))
    }

    @Test
    fun onlyOneConnectionAtATime() {
        val c = conn()
        val all = ArrayList<HrAction>()
        all += c.setSensor("AA:BB")
        all += c.onConnectionState(false, 133)
        all += c.onRetryDue()
        all += c.setSensor("CC:DD")
        all += c.kick()
        all += c.onConnectionState(true, 0)
        all += c.onServices(true, false, false)
        all += c.onRetryDue()
        all += c.onBluetooth(false)
        all += c.onBluetooth(true)
        // Між двома Connect завжди є Close.
        var open = false
        for (a in all) {
            when (a) {
                HrAction.Connect -> {
                    assertFalse(open, "Connect при відкритому з'єднанні: $all")
                    open = true
                }
                HrAction.Close -> open = false
                else -> Unit
            }
        }
    }

    @Test
    fun watchdogs() {
        val c = conn()
        c.setSensor("AA:BB")
        now = 15_001
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(1_000)), c.check(), "зависле під'єднання")
        c.onRetryDue()
        c.onConnectionState(true, 0)
        now += 5_001
        assertEquals(HrAction.Close, c.check().first(), "discover без відповіді")
        c.onRetryDue()
        c.onConnectionState(true, 0)
        c.onServices(true, true, false)
        c.onOpDone(HrAction.Subscribe, true)
        c.onMeasurement(HrMeasurement(90, SensorContact.DETECTED, null, emptyList()))
        now += 19_000
        c.check()
        assertEquals(SensorLink.CONNECTED, c.link)
        now += 1_001
        assertEquals(HrAction.Close, c.check().first(), "20 с без вимірювань — перепідключення")
        assertEquals("немає вимірювань 20 с", c.lastProblem)
    }

    @Test
    fun missingHeartRateServiceOrFailedSubscribe() {
        val c = conn()
        c.setSensor("AA:BB")
        c.onConnectionState(true, 0)
        assertEquals(HrAction.Close, c.onServices(true, hasHeartRate = false, hasBattery = true).first())
        c.onRetryDue()
        c.onConnectionState(true, 0)
        c.onServices(true, true, false)
        assertEquals(HrAction.Close, c.onOpDone(HrAction.Subscribe, false).first())
    }

    @Test
    fun kickSkipsTheBackoffOnlyWhileWaiting() {
        val c = conn()
        c.setSensor("AA:BB")
        assertEquals(emptyList(), c.kick(), "під'єднання вже йде")
        repeat(4) {
            c.onConnectionState(false, 8)
            c.onRetryDue()
        }
        c.onConnectionState(false, 8)
        assertEquals(listOf(HrAction.CancelRetry, HrAction.Connect), c.kick())
        assertEquals(listOf(HrAction.Close, HrAction.ScheduleRetry(1_000)), c.onConnectionState(false, 8), "kick скидає backoff")
    }

    @Test
    fun forgetAndBluetoothOff() {
        val c = conn().ready()
        c.onMeasurement(HrMeasurement(90, SensorContact.DETECTED, null, emptyList()))
        assertEquals(listOf(HrAction.Close, HrAction.CancelRetry), c.onBluetooth(false))
        assertEquals(SensorLink.BLUETOOTH_OFF, c.link)
        assertEquals(emptyList(), c.onRetryDue())
        assertEquals(listOf(HrAction.Connect), c.onBluetooth(true))
        assertEquals(listOf(HrAction.Close, HrAction.CancelRetry), c.setSensor(null))
        assertEquals(SensorLink.OFF, c.link)
        assertNull(c.reading)
        assertNull(c.batteryPercent)
        c.onMeasurement(HrMeasurement(90, SensorContact.DETECTED, null, emptyList()))
        assertNull(c.reading, "забутий датчик не дає пульсу")
    }

    // ---- Сторож

    @Test
    fun heartRateCodeSendsNothingToTheTreadmill() {
        val roots = listOf(File("src/main/kotlin"), File("../app/src/main/kotlin/io/github/lakie/treadmill/app/hr"))
        roots.forEach { assertTrue(it.isDirectory, "немає ${it.absolutePath}") }
        val forbidden = Regex(
            """ITreadmill|TreadmillApi|ConsoleRuntime|ConsoleController|TreadmillPort|HumanTap|ControlCore|LinkHost|treadmill\.(link|control|api|protocol|serial)\b|""" +
                """\b`?stop`?\s*\(|::\s*`?stop\b|\b(setSpeed|setIncline|speedStep|inclineStep|speedPreset|inclinePreset|inclineZero|emulatorKey|resumeProgram|startProgram)\s*\(""",
        )
        val bad = roots.flatMap { r ->
            r.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
                f.readLines().mapIndexedNotNull { i, l -> if (!l.trimStart().startsWith("*") && forbidden.containsMatchIn(l.substringBefore("//"))) "${f.name}:${i + 1}: ${l.trim()}" else null }
            }
        }
        assertEquals(emptyList(), bad)
    }
}
