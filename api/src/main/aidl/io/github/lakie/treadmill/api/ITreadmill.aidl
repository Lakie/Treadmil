package io.github.lakie.treadmill.api;

import io.github.lakie.treadmill.api.ITreadmillListener;
import io.github.lakie.treadmill.api.TreadmillState;

/**
 * Сервіс доріжки (ADR 0001, Р5). Коди результатів, ролі й стани — у TreadmillApi.
 *
 * Читання (getState, registerListener) — дозвіл <applicationId>.permission.READ_TREADMILL або
 * наш підпис. Керування — токен з requestControl: наші застосунки отримують його одразу,
 * сторонні — після згоди людини на консолі (RESULT_NEEDS_CONSENT: запит показано, повторіть
 * виклик пізніше). Сервіс ніколи не шле STOP сам: смерть клієнта лише забирає в нього керування.
 */
interface ITreadmill {
    int apiVersion();

    TreadmillState getState();

    void registerListener(ITreadmillListener listener);

    void unregisterListener(ITreadmillListener listener);

    /**
     * Отримати керування. role — TreadmillApi.ROLE_* (UI і PROGRAM — лише для нашого підпису).
     * client — будь-який Binder клієнта: його смерть знімає керування (без STOP).
     * Повертає токен (> 0) або від'ємний код результату (-RESULT_*).
     */
    long requestControl(int role, IBinder client);

    int releaseControl(long token);

    /** Старт за Р3a: START → відлік → швидкість → нахил. Перший старт стороннього пакета потребує згоди. */
    int start(long token, int targetSpeedTenthsKmh, int targetInclinePercent);

    int setSpeed(long token, int speedTenthsKmh);

    int setIncline(long token, int inclinePercent);

    /** STOP — лише явна дія людини або стороннього застосунку з дозволом «керування». */
    int stop(long token);

    /** Повернути керування програмі/застосунку після ручного втручання (лише роль UI). */
    int resume(long token);

    /** Р7.6: перед самопереустановкою (лише наш підпис і лише в спокої). STOP не шлеться. */
    int prepareForUpdate();

    /** Перемкнути «доріжка / емулятор» (TreadmillApi.MODE_*; лише наш підпис, лише в спокої). */
    int setTransportMode(int mode);

    /** Кнопка клавіатури емулятора (TreadmillApi.KEY_*; лише наш підпис і лише в режимі емулятора). */
    int emulatorKey(int key);

    /**
     * Особисті ліміти профілю (лише наші застосунки): км/год × 10 і %;
     * `TreadmillApi.NO_LIMIT` (-1) — без особистого обмеження; 0 — справжній ліміт (нахил 0 %). Діють разом із системними (менше значення) на поточний і наступні лінки.
     */
    int setProfileLimits(int maxSpeedTenthsKmh, int maxInclinePercent);

    /** Сторонні застосунки з дозволами (лише наші): рядки `пакет|CONTROL,START`. */
    List<String> grantedApps();

    /** Відкликати всі дозволи пакета (лише наші). Активний клієнт втрачає керування, STOP не шлеться. */
    int revokeApp(String packageName);

    /**
     * Запит читання історії тренувань (API 2). Потрібен оголошений дозвіл `READ_HISTORY`.
     * RESULT_OK — можна читати провайдер `<пакет консолі>.history`; RESULT_NEEDS_CONSENT — діалог
     * на консолі показано, повторіть після згоди; RESULT_NEEDS_CONSENT_LATER — покажемо, коли
     * полотно зупиниться; RESULT_NOT_ALLOWED — відмовлено (повтор — не раніше ніж за 10 хв).
     * Наші застосунки — RESULT_OK без діалогу.
     */
    int requestHistoryAccess();

    /**
     * API 4: BLE-пульсометр профілю (лише наші застосунки): MAC-адреса або null — без пульсометра.
     * Під'єднується процес сервісу; пульс з'являється в стані (`heartRateSource` = HR_SOURCE_BLE).
     * Доріжці нічого не шле.
     */
    int setHeartRateSensor(String address);
}
