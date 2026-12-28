package io.github.lakie.treadmill.hr

/** Звідки пульс у стані доріжки. */
public enum class HrSource { NONE, HANDRAIL, BLE }

/** Останнє вимірювання BLE з часом надходження (монотонний годинник, мс). */
public data class HrReading(val bpm: Int, val atMs: Long, val contact: SensorContact = SensorContact.NOT_SUPPORTED)

/**
 * Вибраний пульс. [fallback] — пульсометр налаштовано, але він мовчить чи без контакту, тож
 * показуємо поручні (екран ставить позначку).
 */
public data class HrChoice(val bpm: Int, val source: HrSource, val fallback: Boolean)

/**
 * Вибір джерела: BLE має пріоритет, коли вимірювання свіже (≤ [FRESH_MS] — той самий поріг,
 * що `ProgramEngine.HR_STALE_MS`; збіг перевіряє тест), у межах і з контактом. Інакше поручні.
 * Застарілий BLE-пульс не показується як поточний: 0 замість старого числа — рушій програм
 * сам бачить «пульс втрачено» і не підвищує навантаження.
 */
public object HrSourceSelector {
    public const val FRESH_MS: Long = 5_000
    public const val MIN_BPM: Int = 30
    public const val MAX_BPM: Int = 240

    public fun isFresh(r: HrReading?, nowMs: Long): Boolean =
        r != null && nowMs - r.atMs in 0..FRESH_MS && r.bpm in MIN_BPM..MAX_BPM && r.contact != SensorContact.NOT_DETECTED

    public fun choose(handrailBpm: Int, ble: HrReading?, sensorConfigured: Boolean, nowMs: Long): HrChoice = when {
        isFresh(ble, nowMs) -> HrChoice(ble!!.bpm, HrSource.BLE, fallback = false)
        handrailBpm > 0 -> HrChoice(handrailBpm, HrSource.HANDRAIL, fallback = sensorConfigured)
        else -> HrChoice(0, HrSource.NONE, fallback = false)
    }
}

/** Рівень сигналу для значка: 0 — немає/невідомо, 1–3 — слабкий…добрий. */
public object SignalLevel {
    public fun of(rssi: Int?): Int = when {
        rssi == null || rssi >= 0 -> 0
        rssi >= -70 -> 3
        rssi >= -85 -> 2
        else -> 1
    }
}
