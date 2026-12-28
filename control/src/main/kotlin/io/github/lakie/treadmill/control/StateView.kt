package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.link.Connection
import io.github.lakie.treadmill.link.ControlSource
import io.github.lakie.treadmill.link.LinkSnapshot
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.StartPhase

/** Стан порту/транспорту сервісу — для UI і гейту OTA. */
public data class PortInfo(
    val mode: TransportMode,
    /** Транспорт відкритий і цикл обміну працює. */
    val open: Boolean,
    /** Остання помилка відкриття/читання (для UI); `null` — без помилок. */
    val error: String? = null,
    val openForMs: Long = 0,
    val bytesSinceOpen: Long = 0,
) {
    public companion object {
        public fun closed(mode: TransportMode, error: String? = null): PortInfo = PortInfo(mode, open = false, error = error)
    }
}

/**
 * Плаский стан для `ITreadmill` (`TreadmillState` у `:api` — ті самі поля). Без Android-типів,
 * щоб перетворення можна було перевірити тестами.
 */
public data class StateView(
    val connection: Connection,
    val motion: Motion,
    val hasStatus: Boolean,
    val speedTenthsKmh: Int,
    val inclinePercent: Int,
    val elapsedSeconds: Int,
    val distanceMeters: Int,
    val heartRateBpm: Int,
    val caloriesKcal: Int,
    val eventCode: Int,
    /** Пакет активного автоматичного джерела; для програми — `program`. */
    val automaticSource: String?,
    val automaticPaused: Boolean,
    val startPhase: StartPhase,
    val keyRemovedSinceIdle: Boolean,
    val safeForUpdate: Boolean,
    val port: PortInfo,
    /** [distanceMeters] — оцінка планшета: пульт дистанції не дає (`DistanceEstimator`). */
    val distanceEstimated: Boolean = false,
) {
    /**
     * Порт відкритий довше за пробу OTA і з нього не прийшло жодного байта: планшет без доріжки
     * (ADR 0001, Р7.4, NO_FRAMES). Лише для справжнього порту.
     */
    val silentPort: Boolean
        get() = port.mode == TransportMode.TREADMILL && port.open && port.error == null &&
            port.bytesSinceOpen == 0L && port.openForMs >= SILENT_PORT_MS

    public companion object {
        /** Стільки ж, скільки проба порту агентом (`SerialGate`). */
        public const val SILENT_PORT_MS: Long = 4_500

        public fun of(snapshot: LinkSnapshot?, port: PortInfo): StateView {
            val s = snapshot?.status
            val connected = snapshot != null && !snapshot.closed
            return StateView(
                connection = if (connected) snapshot!!.connection else Connection.LOST,
                motion = if (connected) snapshot!!.motion else Motion.UNKNOWN,
                hasStatus = s != null,
                speedTenthsKmh = s?.speedTenthsKmh ?: 0,
                inclinePercent = s?.inclinePercent ?: 0,
                elapsedSeconds = s?.elapsedSeconds ?: 0,
                distanceMeters = if (s == null) 0 else snapshot?.distanceMeters ?: 0,
                heartRateBpm = s?.heartRateBpm ?: 0,
                caloriesKcal = s?.caloriesKcal ?: 0,
                eventCode = s?.eventCode ?: 0,
                automaticSource = when (val a = snapshot?.automaticSource) {
                    is ControlSource.External -> a.packageName
                    ControlSource.Program -> PROGRAM
                    else -> null
                },
                automaticPaused = snapshot?.automaticPaused ?: false,
                startPhase = snapshot?.startSequence?.phase ?: StartPhase.NONE,
                keyRemovedSinceIdle = snapshot?.keyRemovedSinceIdle ?: false,
                safeForUpdate = connected && snapshot!!.safeForUpdate,
                port = port,
                distanceEstimated = s != null && snapshot?.distanceEstimated == true,
            )
        }

        public const val PROGRAM: String = "program"
    }
}
