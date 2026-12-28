package io.github.lakie.treadmill.api

/**
 * Константи контракту `ITreadmill` (ADR 0001, Р5).
 *
 * Під'єднання: `Intent(ACTION_BIND).setPackage(<пакет консолі>)` + `bindService`.
 * Дозвіл на читання — `<пакет консолі>` + [READ_PERMISSION_SUFFIX].
 */
object TreadmillApi {
    /**
     * 2: `requestHistoryAccess()`. 3: код `RESULT_PROFILE_LIMIT` (15) у setSpeed / setIncline.
     * 4: BLE-пульсометр — у `TreadmillState` поля `heartRateSource`, `hrSensorState`,
     * `hrSensorBatteryPercent`, `hrSensorRssi`; `heartRateBpm` — вже вибране джерело.
     * 5: `TreadmillState.distanceEstimated` — пульт R804 дистанції не дає, `distanceMeters` рахує
     * сервіс інтегруванням підтвердженої швидкості.
     */
    const val API_VERSION = 5

    const val ACTION_BIND = "io.github.lakie.treadmill.action.TREADMILL"

    /** Дозвіл читання стану (`normal`): `<applicationId>.permission.READ_TREADMILL`. */
    const val READ_PERMISSION_SUFFIX = ".permission.READ_TREADMILL"

    /**
     * Читання історії (`normal`): `<applicationId>.permission.READ_HISTORY`. Лише заявка — дані
     * провайдер віддає після згоди людини на консолі (`ITreadmill.requestHistoryAccess`).
     */
    const val HISTORY_PERMISSION_SUFFIX = ".permission.READ_HISTORY"

    /** Signature-дозвіл наших застосунків: `<applicationId>.permission.TREADMILL_ADMIN`. */
    const val ADMIN_PERMISSION_SUFFIX = ".permission.TREADMILL_ADMIN"

    // ---- Коди результатів (ті самі числа, що й `ResultCode` у :control).
    const val RESULT_OK = 0
    const val RESULT_NO_LINK = 1
    const val RESULT_NOT_IDLE = 2
    const val RESULT_NOT_MOVING = 3
    const val RESULT_KEY_REMOVED = 4
    const val RESULT_BUSY = 5
    const val RESULT_PAUSED = 6
    const val RESULT_NOT_ALLOWED = 7
    const val RESULT_CLOSED = 8
    const val RESULT_NEEDS_CONSENT = 9
    const val RESULT_INVALID_TOKEN = 10
    const val RESULT_NOT_SAFE = 11
    const val RESULT_UNAVAILABLE = 12
    /** Запит згоди в черзі: людина побачить його на консолі, коли полотно зупиниться. */
    const val RESULT_NEEDS_CONSENT_LATER = 13
    /** Забагато токенів або підписок від одного застосунку. */
    const val RESULT_LIMIT = 14

    /** Ліміт профілю: швидкість чи нахил вище не можна, а знижувати нижче поточного без запиту не будемо. */
    const val RESULT_PROFILE_LIMIT = 15

    /** `setProfileLimits`: без особистого обмеження (0 — це справжній ліміт). */
    const val NO_LIMIT = -1

    // ---- Ролі клієнта.
    const val ROLE_UI = 0
    const val ROLE_PROGRAM = 1
    const val ROLE_EXTERNAL = 2

    // ---- Зв'язок з клавіатурою.
    const val CONNECTION_CONNECTED = 0
    const val CONNECTION_STALE = 1
    const val CONNECTION_LOST = 2

    // ---- Рух полотна.
    const val MOTION_IDLE = 0
    const val MOTION_COUNTDOWN = 1
    const val MOTION_MOVING = 2
    const val MOTION_BRAKING = 3
    const val MOTION_UNKNOWN = 4

    // ---- Фаза послідовності старту.
    const val START_NONE = 0
    const val START_STARTING = 1
    const val START_COUNTDOWN = 2
    const val START_SETTING_SPEED = 3
    const val START_SETTING_INCLINE = 4
    const val START_DONE = 5
    const val START_ABORTED = 6

    // ---- Транспорт.
    const val MODE_TREADMILL = 0
    const val MODE_EMULATOR = 1

    // ---- Джерело пульсу (`TreadmillState.heartRateSource`).
    const val HR_SOURCE_NONE = 0
    /** Поручні доріжки (кадр клавіатури). */
    const val HR_SOURCE_HANDRAIL = 1
    /** BLE-пульсометр (Heart Rate Profile); пріоритет, поки вимірювання свіже (≤ 5 с). */
    const val HR_SOURCE_BLE = 2

    // ---- Стан BLE-пульсометра (`TreadmillState.hrSensorState`).
    const val HR_SENSOR_OFF = 0
    const val HR_SENSOR_CONNECTING = 1
    const val HR_SENSOR_CONNECTED = 2
    const val HR_SENSOR_RECONNECTING = 3
    const val HR_SENSOR_BLUETOOTH_OFF = 4

    // ---- Кнопки клавіатури емулятора.
    const val KEY_START = 0
    const val KEY_STOP = 1
    const val KEY_PULL = 2
    const val KEY_INSERT = 3
    const val KEY_SPEED_UP = 4
    const val KEY_SPEED_DOWN = 5
}
