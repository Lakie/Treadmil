package io.github.lakie.treadmill.hr

/** Що зробити з GATT (виконує Android-шар у процесі `:link`, по одній дії, у порядку списку). */
public sealed class HrAction {
    /** `connectGatt(autoConnect = false, TRANSPORT_LE)`. Попереднє з'єднання вже закрито. */
    public object Connect : HrAction()

    /** `disconnect()` + `close()` і забути об'єкт — після будь-якого розриву (капризи GATT Android 6). */
    public object Close : HrAction()

    public object Discover : HrAction()

    /** `setCharacteristicNotification(0x2A37)` + запис CCC 0x2902 = notify. */
    public object Subscribe : HrAction()

    public object ReadBattery : HrAction()

    public object ReadRssi : HrAction()

    public data class ScheduleRetry(val delayMs: Long) : HrAction()

    public object CancelRetry : HrAction()

    override fun toString(): String = javaClass.simpleName
}

/** Стан пульсометра для UI і `TreadmillState`. */
public enum class SensorLink { OFF, CONNECTING, CONNECTED, RECONNECTING, BLUETOOTH_OFF }

/**
 * Автомат з'єднання з BLE-пульсометром (docs/dev/heart-rate.md). Чиста логіка без Android:
 * події GATT на вході, [HrAction] на виході. Правила для капризного стеку Android 6:
 * - одне GATT-з'єднання за раз: [HrAction.Connect] лише після [HrAction.Close];
 * - після будь-якого розриву чи помилки — [HrAction.Close], потім повтор з [Backoff];
 * - `status 133` (GATT_ERROR) — до двох швидких повторів (500 мс), далі звичайний backoff;
 * - GATT-операції строго по одній ([pending] / [onOpDone]), кожна з таймаутом;
 * - зависле під'єднання, операція чи тиша без вимірювань ([silenceMs]) — розрив і повтор.
 *
 * Модуль пульсу **не має жодного доступу до доріжки** і нічого їй не шле (тест-сторож).
 */
public class HrConnection(
    private val clock: () -> Long,
    private val backoff: Backoff = Backoff(),
    private val connectTimeoutMs: Long = 15_000,
    private val opTimeoutMs: Long = 5_000,
    private val silenceMs: Long = 20_000,
    private val rssiEveryMs: Long = 5_000,
) {
    private enum class Phase { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, READY, WAITING, BLUETOOTH_OFF }

    private var phase = Phase.IDLE
    private var phaseSince = 0L
    private var bluetoothOn = true
    private var quick133 = 0
    private val queue = ArrayDeque<HrAction>()
    private var inFlight: HrAction? = null
    private var inFlightSince = 0L
    private var lastDataAt = 0L
    private var lastRssiAt = 0L

    /** Адреса вибраного датчика (MAC; у журнал не пишеться). */
    public var address: String? = null
        private set

    public var reading: HrReading? = null
        private set

    public var batteryPercent: Int? = null
        private set

    public var rssi: Int? = null
        private set

    /** Причина останнього розриву — для журналу й діагностики (без MAC). */
    public var lastProblem: String? = null
        private set

    /** Операція, що виконується зараз (для перевірки відповіді GATT). */
    public val pending: HrAction? get() = inFlight

    public val link: SensorLink
        get() = when {
            address == null -> SensorLink.OFF
            !bluetoothOn -> SensorLink.BLUETOOTH_OFF
            phase == Phase.READY -> SensorLink.CONNECTED
            backoff.attempts > 0 -> SensorLink.RECONNECTING
            else -> SensorLink.CONNECTING
        }

    /** Вибрати датчик (null — забути). Старе з'єднання закривається. */
    public fun setSensor(newAddress: String?): List<HrAction> {
        if (newAddress == address) return emptyList()
        val out = ArrayList<HrAction>()
        if (phase != Phase.IDLE && phase != Phase.BLUETOOTH_OFF) out += HrAction.Close
        out += HrAction.CancelRetry
        resetLink()
        address = newAddress
        reading = null
        batteryPercent = null
        rssi = null
        backoff.reset()
        quick133 = 0
        phase = Phase.IDLE
        if (newAddress != null && bluetoothOn) connect(out)
        return out
    }

    public fun onBluetooth(on: Boolean): List<HrAction> {
        if (on == bluetoothOn) return emptyList()
        bluetoothOn = on
        val out = ArrayList<HrAction>()
        if (!on) {
            if (phase != Phase.IDLE) out += HrAction.Close
            out += HrAction.CancelRetry
            resetLink()
            phase = Phase.BLUETOOTH_OFF
        } else if (address != null) {
            backoff.reset()
            connect(out)
        } else {
            phase = Phase.IDLE
        }
        return out
    }

    /** `onConnectionStateChange`. [connected] — newState == CONNECTED. */
    public fun onConnectionState(connected: Boolean, status: Int): List<HrAction> {
        if (address == null) return emptyList()
        if (connected && status == GATT_SUCCESS) {
            if (phase != Phase.CONNECTING) return emptyList()
            setPhase(Phase.DISCOVERING)
            queue.clear()
            val out = ArrayList<HrAction>()
            enqueue(HrAction.Discover, out)
            return out
        }
        if (phase == Phase.IDLE || phase == Phase.WAITING || phase == Phase.BLUETOOTH_OFF) return emptyList()
        return failure(if (connected) "помилка під'єднання (status $status)" else "розрив (status $status)", status)
    }

    /** `onServicesDiscovered`. */
    public fun onServices(ok: Boolean, hasHeartRate: Boolean, hasBattery: Boolean): List<HrAction> {
        if (inFlight != HrAction.Discover) return emptyList()
        inFlight = null
        if (!ok) return failure("сервіси не прочитано", -1)
        if (!hasHeartRate) return failure("немає сервісу пульсу 0x180D", -1)
        setPhase(Phase.SUBSCRIBING)
        val out = ArrayList<HrAction>()
        enqueue(HrAction.Subscribe, out)
        if (hasBattery) enqueue(HrAction.ReadBattery, out)
        return out
    }

    /**
     * Завершення операції черги (`onDescriptorWrite`, `onCharacteristicRead`, `onReadRemoteRssi`)
     * або відмова її запустити (метод GATT повернув false).
     */
    public fun onOpDone(op: HrAction, ok: Boolean): List<HrAction> {
        if (inFlight != op) return emptyList()
        inFlight = null
        val out = ArrayList<HrAction>()
        when (op) {
            HrAction.Subscribe -> {
                if (!ok) return failure("notify не ввімкнено", -1)
                setPhase(Phase.READY)
                lastDataAt = clock()
                lastRssiAt = clock()
                backoff.reset()
                quick133 = 0
                lastProblem = null
            }
            else -> Unit // батарея й RSSI — необов'язкові
        }
        pump(out)
        return out
    }

    public fun onBattery(percent: Int?) {
        if (percent != null) batteryPercent = percent
    }

    public fun onRssi(value: Int) {
        rssi = value
    }

    public fun onMeasurement(m: HrMeasurement) {
        if (address == null) return
        val now = clock()
        lastDataAt = now
        reading = HrReading(m.bpm, now, m.contact)
    }

    /** Настав час повтору. */
    public fun onRetryDue(): List<HrAction> {
        if (phase != Phase.WAITING || address == null || !bluetoothOn) return emptyList()
        val out = ArrayList<HrAction>()
        connect(out)
        return out
    }

    /**
     * Негайна спроба без очікування backoff: вибір профілю, старт тренування, «Під'єднати».
     * Під'єднання, що вже йде, не чіпає.
     */
    public fun kick(): List<HrAction> {
        if (phase != Phase.WAITING || address == null || !bluetoothOn) return emptyList()
        backoff.reset()
        quick133 = 0
        val out = arrayListOf<HrAction>(HrAction.CancelRetry)
        connect(out)
        return out
    }

    /** Раз на секунду: сторожі часу й періодичний RSSI. */
    public fun check(): List<HrAction> {
        val now = clock()
        when {
            (phase == Phase.CONNECTING || phase == Phase.DISCOVERING || phase == Phase.SUBSCRIBING) && now - phaseSince > connectTimeoutMs ->
                return failure("під'єднання зависло", -1)
            inFlight != null && now - inFlightSince > opTimeoutMs -> return failure("операція ${inFlight} без відповіді", -1)
            phase == Phase.READY && now - lastDataAt > silenceMs -> return failure("немає вимірювань ${silenceMs / 1000} с", -1)
        }
        val out = ArrayList<HrAction>()
        if (phase == Phase.READY && inFlight == null && queue.isEmpty() && now - lastRssiAt >= rssiEveryMs) {
            lastRssiAt = now
            enqueue(HrAction.ReadRssi, out)
        }
        return out
    }

    private fun failure(problem: String, status: Int): List<HrAction> {
        lastProblem = problem
        resetLink()
        setPhase(Phase.WAITING)
        val delay = if (status == GATT_ERROR && quick133 < QUICK_133_RETRIES) {
            quick133++
            QUICK_133_DELAY_MS
        } else {
            backoff.next()
        }
        return listOf(HrAction.Close, HrAction.ScheduleRetry(delay))
    }

    private fun connect(out: MutableList<HrAction>) {
        resetLink()
        setPhase(Phase.CONNECTING)
        out += HrAction.Connect
    }

    private fun resetLink() {
        queue.clear()
        inFlight = null
        rssi = null
    }

    private fun enqueue(op: HrAction, out: MutableList<HrAction>) {
        queue.addLast(op)
        pump(out)
    }

    private fun pump(out: MutableList<HrAction>) {
        if (inFlight != null) return
        val next = queue.removeFirstOrNull() ?: return
        inFlight = next
        inFlightSince = clock()
        out += next
    }

    private fun setPhase(p: Phase) {
        phase = p
        phaseSince = clock()
    }

    public companion object {
        public const val GATT_SUCCESS: Int = 0
        /** GATT_ERROR — найчастіша «133» на Android 5–6. */
        public const val GATT_ERROR: Int = 133
        public const val QUICK_133_RETRIES: Int = 2
        public const val QUICK_133_DELAY_MS: Long = 500
    }
}
