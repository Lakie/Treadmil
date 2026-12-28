package io.github.lakie.treadmill.app.hr

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import io.github.lakie.treadmill.hr.HeartRateParser

/** Знайдений датчик. [heartRate] — оголошує сервіс пульсу 0x180D у рекламі. */
data class FoundSensor(val address: String, val name: String, val rssi: Int, val heartRate: Boolean)

/**
 * Пошук BLE-пульсометрів (головний процес, лише за дотиком «Шукати»). Сам скан не тримає
 * GATT-з'єднання: під'єднується лише процес `:link` ([BleHeartRate]). Усе — з головного потоку.
 */
@SuppressLint("MissingPermission")
object HrScanner {
    private const val SCAN_MS = 15_000L
    private val main = Handler(Looper.getMainLooper())
    private var callback: ScanCallback? = null
    private var stopAt: Runnable? = null

    val scanning: Boolean get() = callback != null

    fun bluetoothOn(): Boolean = BluetoothAdapter.getDefaultAdapter()?.isEnabled == true

    fun hasBluetooth(): Boolean = BluetoothAdapter.getDefaultAdapter() != null

    /**
     * [onUpdate] — усі знайдені (пульсометри першими, далі за сигналом); [onDone] — кінець пошуку,
     * з поясненням помилки або null.
     */
    fun start(onUpdate: (List<FoundSensor>) -> Unit, onDone: (String?) -> Unit) {
        cancel()
        val scanner = BluetoothAdapter.getDefaultAdapter()?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: return onDone("Bluetooth вимкнено")
        val found = LinkedHashMap<String, FoundSensor>()
        val hrUuid = ParcelUuid.fromString(HeartRateParser.HEART_RATE_SERVICE)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                val record = result.scanRecord
                val hr = record?.serviceUuids?.contains(hrUuid) == true
                val name = (record?.deviceName ?: d.name)?.trim()?.take(40)?.filter { it >= ' ' }
                // Безіменні пристрої без сервісу пульсу — не пульсометри (навушники, маячки).
                if (!hr && name.isNullOrEmpty()) return
                found[d.address] = FoundSensor(d.address, name?.ifEmpty { null } ?: "Пульсометр", result.rssi, hr)
                onUpdate(found.values.sortedWith(compareByDescending<FoundSensor> { it.heartRate }.thenByDescending { it.rssi }))
            }

            override fun onScanFailed(errorCode: Int) {
                finish("Пошук не вдався (код $errorCode). Вимкніть і ввімкніть Bluetooth.")
            }

            fun finish(error: String?) {
                if (callback !== this) return
                cancel()
                onDone(error)
            }
        }
        callback = cb
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, cb)
        } catch (e: SecurityException) {
            callback = null
            return onDone("Немає дозволу на пошук Bluetooth")
        }
        val r = Runnable { cb.finish(null) }
        stopAt = r
        main.postDelayed(r, SCAN_MS)
    }

    fun cancel() {
        stopAt?.let { main.removeCallbacks(it) }
        stopAt = null
        val cb = callback ?: return
        callback = null
        runCatching { BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner?.stopScan(cb) }
    }
}

/**
 * На Android 6 BLE-скан потребує `ACCESS_COARSE_LOCATION` (runtime). Просимо лише за дотиком
 * «Шукати»; місцезнаходження не використовуємо.
 */
object LocationPermission {
    const val PERMISSION = Manifest.permission.ACCESS_COARSE_LOCATION
    const val REQUEST_CODE = 0x4e1
    private var pending: ((Boolean) -> Unit)? = null

    fun granted(context: Context): Boolean = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun request(activity: Activity, then: (granted: Boolean) -> Unit) {
        if (granted(activity)) return then(true)
        pending = then
        activity.requestPermissions(arrayOf(PERMISSION), REQUEST_CODE)
    }

    /** З `Activity.onRequestPermissionsResult`. @return true, якщо це був наш запит. */
    fun onResult(requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != REQUEST_CODE) return false
        val then = pending
        pending = null
        then?.invoke(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
        return true
    }
}

/** Пульсометр профілю (у кожного свій ремінець). Адреса лише локально, у prefs головного процесу. */
class HrBindings(context: Context) {
    private val prefs = context.getSharedPreferences("heart_rate_bindings", Context.MODE_PRIVATE)

    data class Binding(val address: String, val name: String)

    fun get(profileId: Long): Binding? {
        val a = prefs.getString("a.$profileId", null) ?: return null
        return Binding(a, prefs.getString("n.$profileId", null) ?: "Пульсометр")
    }

    fun set(profileId: Long, sensor: FoundSensor) {
        prefs.edit().putString("a.$profileId", sensor.address).putString("n.$profileId", sensor.name).apply()
    }

    fun forget(profileId: Long) {
        prefs.edit().remove("a.$profileId").remove("n.$profileId").apply()
    }
}
