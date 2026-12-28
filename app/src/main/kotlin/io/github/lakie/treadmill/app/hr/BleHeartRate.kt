package io.github.lakie.treadmill.app.hr

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import io.github.lakie.treadmill.diag.Diag
import io.github.lakie.treadmill.hr.HeartRateParser
import io.github.lakie.treadmill.hr.HrAction
import io.github.lakie.treadmill.hr.HrChoice
import io.github.lakie.treadmill.hr.HrConnection
import io.github.lakie.treadmill.hr.HrReading
import io.github.lakie.treadmill.hr.HrSource
import io.github.lakie.treadmill.hr.HrSourceSelector
import io.github.lakie.treadmill.hr.SensorLink
import java.util.UUID

/** Пульс для стану доріжки: вибране джерело плюс стан пульсометра. */
data class HeartRateView(
    val choice: HrChoice,
    val link: SensorLink,
    val batteryPercent: Int?,
    val rssi: Int?,
    /** Останнє BLE-вимірювання свіже (≤ 5 с). */
    val fresh: Boolean,
)

/**
 * BLE-пульсометр (Heart Rate Profile 0x180D) у процесі `:link` (docs/dev/heart-rate.md):
 * пульс стає частиною стану доріжки для програм консолі й сторонніх застосунків.
 *
 * Логіка — у [HrConnection] (`:hr`, з тестами); тут лише виконання дій над GATT. Усі виклики й
 * колбеки — в одному потоці `hr-gatt`, по одній операції. Модуль нічого не шле доріжці.
 *
 * У журнал — лише стани й причини розривів: без MAC-адреси і без значень пульсу.
 */
@SuppressLint("MissingPermission") // BLUETOOTH / BLUETOOTH_ADMIN — normal, оголошено в маніфесті.
class BleHeartRate(private val context: Context, private val onChange: () -> Unit) {
    private val thread = HandlerThread("hr-gatt").apply { start() }
    private val handler = Handler(thread.looper)
    private val machine = HrConnection({ SystemClock.elapsedRealtime() })
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private var gatt: BluetoothGatt? = null
    private var lastLink: SensorLink? = null

    @Volatile
    private var lastReading: HrReading? = null

    @Volatile
    private var view = HeartRateView(HrChoice(0, HrSource.NONE, false), SensorLink.OFF, null, null, false)

    private val retry = Runnable { exec(machine.onRetryDue()) }

    private val tick = object : Runnable {
        override fun run() {
            exec(machine.check())
            publish()
            handler.postDelayed(this, 1_000)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val on = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF) == BluetoothAdapter.STATE_ON
            handler.post { exec(machine.onBluetooth(on)) }
        }
    }

    /** Вибрати датчик профілю (null — без пульсометра). Лише наші застосунки (перевіряє сервіс). */
    fun setSensor(address: String?) {
        val a = address?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
        handler.post {
            if (a != machine.address) {
                prefs.edit().putString(KEY_ADDRESS, a).apply()
                Diag.log("hr", if (a == null) "пульсометр не вибрано" else "вибрано пульсометр")
            }
            exec(machine.setSensor(a))
            exec(machine.kick())
        }
    }

    /** Старт тренування / вибір профілю: під'єднатися зараз, не чекаючи backoff. */
    fun kick() {
        handler.post { exec(machine.kick()) }
    }

    /** Пульс для стану: BLE, якщо свіжий, інакше поручні ([handrailBpm] з кадру клавіатури). */
    fun merge(handrailBpm: Int): HeartRateView {
        val v = view
        val reading = lastReading
        val now = SystemClock.elapsedRealtime()
        val choice = HrSourceSelector.choose(handrailBpm, reading, v.link != SensorLink.OFF, now)
        return v.copy(choice = choice, fresh = HrSourceSelector.isFresh(reading, now))
    }

    private fun publish() {
        val link = machine.link
        lastReading = machine.reading
        val next = HeartRateView(view.choice, link, machine.batteryPercent, machine.rssi, false)
        if (link != lastLink) {
            Diag.log("hr", "пульсометр: $link" + (machine.lastProblem?.let { " ($it)" } ?: ""))
            lastLink = link
        }
        val changed = next.link != view.link || next.batteryPercent != view.batteryPercent || next.rssi != view.rssi
        view = next
        if (changed) onChange()
    }

    // ---- Виконання дій автомата (потік hr-gatt)

    private fun exec(actions: List<HrAction>) {
        for (a in actions) {
            try {
                run(a)
            } catch (e: RuntimeException) {
                // SecurityException / DeadObject у стеку Bluetooth — як розрив.
                Diag.log("hr", "GATT: ${a} — ${e.javaClass.simpleName}")
                closeGatt()
                if (a == HrAction.Connect) exec(machine.onConnectionState(false, -1))
            }
        }
        publish()
    }

    private fun run(a: HrAction) {
        when (a) {
            HrAction.Connect -> {
                closeGatt() // одне з'єднання за раз
                val address = machine.address ?: return
                val device = adapter?.takeIf { it.isEnabled }?.getRemoteDevice(address)
                    ?: return exec(machine.onBluetooth(false))
                gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) exec(machine.onConnectionState(false, -1))
            }
            HrAction.Close -> closeGatt()
            HrAction.Discover -> if (gatt?.discoverServices() != true) exec(machine.onServices(false, false, false))
            HrAction.Subscribe -> if (!subscribe()) exec(machine.onOpDone(HrAction.Subscribe, false))
            HrAction.ReadBattery -> {
                val ch = gatt?.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)
                if (ch == null || gatt?.readCharacteristic(ch) != true) exec(machine.onOpDone(HrAction.ReadBattery, false))
            }
            HrAction.ReadRssi -> if (gatt?.readRemoteRssi() != true) exec(machine.onOpDone(HrAction.ReadRssi, false))
            is HrAction.ScheduleRetry -> {
                handler.removeCallbacks(retry)
                handler.postDelayed(retry, a.delayMs)
            }
            HrAction.CancelRetry -> handler.removeCallbacks(retry)
        }
    }

    private fun subscribe(): Boolean {
        val g = gatt ?: return false
        val ch = g.getService(HR_SERVICE)?.getCharacteristic(HR_MEASUREMENT) ?: return false
        if (!g.setCharacteristicNotification(ch, true)) return false
        val d = ch.getDescriptor(CCC) ?: return false
        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return g.writeDescriptor(d)
    }

    /** `disconnect()` + `close()`: на Android 6 без close() з'єднання «висять» і дають 133. */
    private fun closeGatt() {
        val g = gatt ?: return
        gatt = null
        runCatching { g.disconnect() }
        runCatching { g.close() }
    }

    // Колбеки приходять на binder-потоці Bluetooth: дані копіюємо одразу, решту — в hr-gatt.
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = on(g) {
            exec(machine.onConnectionState(newState == BluetoothProfile.STATE_CONNECTED, status))
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = on(g) {
            val ok = status == BluetoothGatt.GATT_SUCCESS
            exec(machine.onServices(ok, ok && g.getService(HR_SERVICE) != null, ok && g.getService(BATTERY_SERVICE) != null))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = on(g) {
            if (d.uuid == CCC) exec(machine.onOpDone(HrAction.Subscribe, status == BluetoothGatt.GATT_SUCCESS))
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            val value = ch.value?.copyOf()
            on(g) {
                if (ch.uuid == BATTERY_LEVEL) {
                    if (status == BluetoothGatt.GATT_SUCCESS && value != null) machine.onBattery(HeartRateParser.parseBattery(value))
                    exec(machine.onOpDone(HrAction.ReadBattery, status == BluetoothGatt.GATT_SUCCESS))
                }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val value = ch.value?.copyOf() ?: return
            if (ch.uuid != HR_MEASUREMENT) return
            on(g) {
                val m = HeartRateParser.parse(value) ?: return@on
                machine.onMeasurement(m)
                lastReading = machine.reading
                onChange()
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) = on(g) {
            if (status == BluetoothGatt.GATT_SUCCESS) machine.onRssi(rssi)
            exec(machine.onOpDone(HrAction.ReadRssi, status == BluetoothGatt.GATT_SUCCESS))
        }
    }

    /** Подія лише від поточного з'єднання: колбеки закритого об'єкта ігноруються. */
    private fun on(g: BluetoothGatt, block: () -> Unit) {
        handler.post {
            if (g !== gatt) return@post
            block()
        }
    }

    // Останнім: потік hr-gatt не має побачити недоініціалізовані поля.
    init {
        context.registerReceiver(btReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, handler)
        handler.post {
            exec(machine.onBluetooth(adapter?.isEnabled == true))
            // Датчик переживає рестарт процесу :link (до першого виклику консолі).
            exec(machine.setSensor(prefs.getString(KEY_ADDRESS, null)))
            handler.postDelayed(tick, 1_000)
        }
    }

    companion object {
        private const val PREFS = "heart_rate_link"
        private const val KEY_ADDRESS = "sensor"
        private val HR_SERVICE: UUID = UUID.fromString(HeartRateParser.HEART_RATE_SERVICE)
        private val HR_MEASUREMENT: UUID = UUID.fromString(HeartRateParser.HEART_RATE_MEASUREMENT)
        private val BATTERY_SERVICE: UUID = UUID.fromString(HeartRateParser.BATTERY_SERVICE)
        private val BATTERY_LEVEL: UUID = UUID.fromString(HeartRateParser.BATTERY_LEVEL)
        private val CCC: UUID = UUID.fromString(HeartRateParser.CCC_DESCRIPTOR)
    }
}
