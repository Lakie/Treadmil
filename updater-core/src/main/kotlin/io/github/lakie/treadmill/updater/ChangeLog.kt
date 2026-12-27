package io.github.lakie.treadmill.updater

/**
 * Журнал лише змін стану: повторні перевірки з тим самим станом не пишуться (R804, run-1102.md,
 * зауваження 6 — зонд порту раз на 5–6 с витісняв корисні записи). [key] — джерело (сервіс, зонд),
 * [state] — те, що має значення (рухається / стоїть / помилка), без лічильників байтів.
 */
public class ChangeLog(private val sink: (String) -> Unit) {
    private val last = HashMap<String, String>()

    /** `true`, якщо стан змінився й [message] записано. */
    @Synchronized
    public fun log(key: String, state: String, message: String): Boolean {
        if (last[key] == state) return false
        last[key] = state
        sink(message)
        return true
    }

    /** Забути стан (наступна перевірка запишеться знову), напр. після встановлення. */
    @Synchronized
    public fun reset(): Unit = last.clear()
}
