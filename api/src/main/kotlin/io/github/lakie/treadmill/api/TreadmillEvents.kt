package io.github.lakie.treadmill.api

/**
 * Broadcast-події консолі (ADR 0001, Р5): рідкісні, лише явні дії (`action`), без персональних даних
 * і без значень телеметрії. Отримувач має тримати дозвіл `<applicationId>` + [RECEIVE_PERMISSION_SUFFIX]
 * (`normal`); без нього Android подію не доставить.
 *
 * ```xml
 * <uses-permission android:name="io.github.lakie.treadmill.permission.RECEIVE_EVENTS"/>
 * <receiver android:name=".TreadmillEventsReceiver" android:exported="true">
 *   <intent-filter><action android:name="io.github.lakie.treadmill.event.WORKOUT_ENDED"/></intent-filter>
 * </receiver>
 * ```
 *
 * Події шле головний процес консолі. Якщо він перезапустився посеред тренування, `WORKOUT_STARTED`
 * може прийти вдруге для тієї самої сесії. Телеметрію в реальному часі дає `ITreadmill`.
 */
object TreadmillEvents {
    /** `normal`: `<applicationId>.permission.RECEIVE_EVENTS`. */
    const val RECEIVE_PERMISSION_SUFFIX = ".permission.RECEIVE_EVENTS"

    const val ACTION_WORKOUT_STARTED = "io.github.lakie.treadmill.event.WORKOUT_STARTED"

    /** Може нести [EXTRA_WORKOUT_ID], якщо тренування збережено в історії. */
    const val ACTION_WORKOUT_ENDED = "io.github.lakie.treadmill.event.WORKOUT_ENDED"
    const val ACTION_KEY_REMOVED = "io.github.lakie.treadmill.event.KEY_REMOVED"
    const val ACTION_LINK_LOST = "io.github.lakie.treadmill.event.LINK_LOST"

    /** Момент події, мілісекунди epoch (`long`). Є в кожній події. */
    const val EXTRA_TIME_MILLIS = "time"

    /** Ідентифікатор тренування в ContentProvider історії (`long`), лише в [ACTION_WORKOUT_ENDED]. */
    const val EXTRA_WORKOUT_ID = "workoutId"
}
