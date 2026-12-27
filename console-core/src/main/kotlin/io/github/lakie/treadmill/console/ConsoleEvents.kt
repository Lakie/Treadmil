package io.github.lakie.treadmill.console

/** Рідкісні події для broadcast (ADR 0001, Р5). Без персональних даних і без значень телеметрії. */
public enum class ConsoleEvent { WORKOUT_STARTED, WORKOUT_ENDED, KEY_REMOVED, LINK_LOST }

/**
 * Виділяє події з потоку кадрів: лише переходи, кожна подія — один раз на перехід.
 *
 * - `WORKOUT_STARTED` / `WORKOUT_ENDED` — початок і кінець сесії запису ([SessionRecorder.isActive]).
 * - `KEY_REMOVED` — ключ вийнято (прапорець «ключ вийнято після спокою» або подія 05); знову — лише
 *   після того, як обидві ознаки зникли.
 * - `LINK_LOST` — зв'язок з клавіатурою зник після того, як був (на старті консолі «немає зв'язку»
 *   подією не вважається). Зокрема й тоді, коли впав сервіс доріжки (стан невідомий).
 *
 * Лише читає кадри, на доріжку нічого не шле.
 */
public class ConsoleEventDetector {
    private var sessionActive = false
    private var keyRemoved = false
    private var linkSeen = false
    private var linkLost = false

    /**
     * @param sessionActive стан запису **після** обробки цього кадру.
     */
    public fun onFrame(t: Telemetry, sessionActive: Boolean): List<ConsoleEvent> {
        val out = ArrayList<ConsoleEvent>(1)
        if (t.link == LinkStatus.LOST) {
            if (linkSeen && !linkLost) out += ConsoleEvent.LINK_LOST
            linkLost = true
        } else {
            linkSeen = true
            linkLost = false
            val key = t.keyRemovedSinceIdle || t.eventCode == Telemetry.EVENT_KEY_REMOVED
            if (key && !keyRemoved) out += ConsoleEvent.KEY_REMOVED
            keyRemoved = key
        }
        if (sessionActive != this.sessionActive) out += if (sessionActive) ConsoleEvent.WORKOUT_STARTED else ConsoleEvent.WORKOUT_ENDED
        this.sessionActive = sessionActive
        return out
    }
}
