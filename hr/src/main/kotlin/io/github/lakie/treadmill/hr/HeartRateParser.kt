package io.github.lakie.treadmill.hr

import kotlin.math.roundToInt

/** Контакт сенсора зі шкірою (біти 1–2 прапорців 0x2A37). */
public enum class SensorContact { NOT_SUPPORTED, NOT_DETECTED, DETECTED }

/**
 * Одне вимірювання Heart Rate Measurement (0x2A37).
 * [rrMs] — RR-інтервали в мілісекундах (у кадрі — одиниці 1/1024 с), у порядку надходження.
 */
public data class HrMeasurement(
    val bpm: Int,
    val contact: SensorContact,
    val energyKj: Int?,
    val rrMs: List<Int>,
)

/**
 * Стандартний профіль Bluetooth SIG (Heart Rate Service 0x180D, Battery Service 0x180F),
 * без вендорських SDK (docs/dev/heart-rate.md).
 */
public object HeartRateParser {
    public const val HEART_RATE_SERVICE: String = "0000180d-0000-1000-8000-00805f9b34fb"
    public const val HEART_RATE_MEASUREMENT: String = "00002a37-0000-1000-8000-00805f9b34fb"
    public const val BATTERY_SERVICE: String = "0000180f-0000-1000-8000-00805f9b34fb"
    public const val BATTERY_LEVEL: String = "00002a19-0000-1000-8000-00805f9b34fb"
    /** Client Characteristic Configuration — увімкнення notify. */
    public const val CCC_DESCRIPTOR: String = "00002902-0000-1000-8000-00805f9b34fb"

    private const val FLAG_UINT16 = 0x01
    private const val FLAG_ENERGY = 0x08
    private const val FLAG_RR = 0x10

    /** @return null — кадр закороткий для оголошених прапорцями полів (пошкоджений). */
    public fun parse(value: ByteArray): HrMeasurement? {
        if (value.isEmpty()) return null
        val flags = value[0].toInt() and 0xFF
        var i = 1
        val bpm: Int
        if (flags and FLAG_UINT16 != 0) {
            if (value.size < i + 2) return null
            bpm = u16(value, i)
            i += 2
        } else {
            if (value.size < i + 1) return null
            bpm = value[i].toInt() and 0xFF
            i += 1
        }
        // Біт 2 — «контакт підтримується», біт 1 — «контакт є».
        val contact = when ((flags shr 1) and 0x03) {
            0x02 -> SensorContact.NOT_DETECTED
            0x03 -> SensorContact.DETECTED
            else -> SensorContact.NOT_SUPPORTED
        }
        var energy: Int? = null
        if (flags and FLAG_ENERGY != 0) {
            if (value.size < i + 2) return null
            energy = u16(value, i)
            i += 2
        }
        val rr = ArrayList<Int>()
        if (flags and FLAG_RR != 0) {
            // Непарний хвостовий байт ігноруємо: кадр обрізано по MTU.
            while (i + 1 < value.size) {
                rr += (u16(value, i) * 1000.0 / 1024.0).roundToInt()
                i += 2
            }
        }
        return HrMeasurement(bpm, contact, energy, rr)
    }

    /** Battery Level (0x2A19): 0–100 %, інакше null. */
    public fun parseBattery(value: ByteArray): Int? = value.firstOrNull()?.toInt()?.and(0xFF)?.takeIf { it <= 100 }

    private fun u16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
}
