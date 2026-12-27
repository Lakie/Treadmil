package io.github.lakie.treadmill.updater

/**
 * Що побачив зонд порту доріжки за час проби (ADR 0001, Р7.4).
 * @property opened порт відкрився;
 * @property readError під час читання була помилка;
 * @property bytesRead скільки байтів прочитано (будь-яких, не лише валідних кадрів);
 * @property safeIdle лінк за валідними кадрами каже «спокій ≥ 3 с» (`LinkSnapshot.safeForUpdate`).
 */
public data class PortProbe(
    val opened: Boolean,
    val readError: Boolean = false,
    val bytesRead: Long = 0,
    val safeIdle: Boolean = false,
)

/**
 * Класифікація проби в [TreadmillGate]. NO_FRAMES на каналі dev означає автовстановлення, тому
 * він можливий **лише** коли порт відкрився, читався без помилок і за весь час не прийшло жодного
 * байта (планшет на столі). Будь-яка невизначеність — не відкрився (EACCES/EBUSY), JNI недоступний,
 * помилка читання, байти є, але кадрів не розібрано (наприклад, порт ділиться з іншим читачем), —
 * це BUSY.
 */
public object GateClassifier {
    public fun classify(probe: PortProbe): TreadmillGate = when {
        !probe.opened || probe.readError -> TreadmillGate.BUSY
        probe.bytesRead == 0L -> TreadmillGate.NO_FRAMES
        probe.safeIdle -> TreadmillGate.SAFE_IDLE
        else -> TreadmillGate.BUSY
    }
}

/**
 * Що сервіс доріжки (`ITreadmill.getState()`) каже про порт і полотно — для гейту Р7.4.
 * @property treadmillPort сервіс працює зі справжнім портом (`false` — режим емулятора: порт ніхто не тримає);
 * @property portOpen порт відкритий і цикл обміну працює;
 * @property portError була помилка відкриття/читання;
 * @property openForMs скільки порт відкритий;
 * @property bytesSinceOpen скільки байтів прийшло з моменту відкриття;
 * @property safeForUpdate лінк каже «спокій ≥ 3 с» за валідними кадрами.
 */
public data class ServiceGateView(
    val treadmillPort: Boolean,
    val portOpen: Boolean,
    val portError: Boolean,
    val openForMs: Long,
    val bytesSinceOpen: Long,
    val safeForUpdate: Boolean,
)

/**
 * Гейт OTA з урахуванням сервісу (ADR 0001, Р7.1, Р7.4). Порт має одного власника: поки сервіс
 * тримає `/dev/ttyS3`, агент його **не відкриває** (два читачі ділять байти) і бере стан із
 * сервісу. Сам читає порт ([probePort]) лише коли сервіс недоступний або працює на емуляторі.
 *
 * NO_FRAMES від сервісу — за тим самим правилом, що й [GateClassifier]: порт відкритий не менше
 * [PROBE_MS] і з моменту відкриття не прийшло **жодного** байта. Якщо кадри колись були, а
 * тепер зник зв'язок — це BUSY: доріжку під'єднано, і що з полотном, невідомо.
 */
public object GateResolver {
    public const val PROBE_MS: Long = 4_500

    /**
     * Гейт лише зі стану сервісу, без зонда порту: `null` — сервісу немає або він на емуляторі,
     * і знати стан справжнього порту можна лише зондом. Для частого опитування (сторінка агента):
     * зонд відкриває `ttyS3`, тож його роблять лише безпосередньо перед встановленням.
     */
    public fun fromServiceOnly(service: ServiceGateView?): TreadmillGate? =
        if (service == null || !service.treadmillPort) null else resolve(service) { error("зонд не потрібен") }

    public fun resolve(service: ServiceGateView?, probePort: () -> PortProbe): TreadmillGate = when {
        service == null || !service.treadmillPort -> GateClassifier.classify(probePort())
        !service.portOpen || service.portError -> TreadmillGate.BUSY
        service.safeForUpdate -> TreadmillGate.SAFE_IDLE
        service.bytesSinceOpen == 0L && service.openForMs >= PROBE_MS -> TreadmillGate.NO_FRAMES
        else -> TreadmillGate.BUSY
    }
}
