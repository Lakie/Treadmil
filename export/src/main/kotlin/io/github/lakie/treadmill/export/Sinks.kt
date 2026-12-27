package io.github.lakie.treadmill.export

/** Результат передачі сесії приймачу. */
public sealed class SinkResult {
    /** @property location де опинилась сесія (ім'я файлу, ідентифікатор у сервісі) — для повідомлення людині. */
    public data class Done(val location: String) : SinkResult()

    /** Потрібна дія людини (дозвіл на сховище, вхід в акаунт). Повтор без неї не допоможе. */
    public data class NeedsUser(val reason: String) : SinkResult()

    /** Тимчасова помилка (немає мережі, диск зайнятий): можна повторити пізніше. */
    public data class Retry(val reason: String) : SinkResult()

    /** Остаточна помилка: повтор не допоможе. */
    public data class Failed(val reason: String) : SinkResult()
}

/**
 * Приймач історії (ADR 0001, Р9): файл, Google Health, далі інші сервіси. Профіль сам обирає
 * приймачі; черга `sync_outbox` (сесія × приймач, статус, спроби) — коли з'явиться мережевий
 * приймач. Виклики — не з головного потоку.
 *
 * Сесія йде назовні лише за явною дією людини: кнопкою або налаштуванням, яке людина ввімкнула сама.
 */
public interface HistorySink {
    /** Стабільний ідентифікатор для черги й налаштувань: `file`, `google-health`. */
    public val id: String

    /** Приймач готовий (є дозвіл, вхід виконано). Не готовий — у черзі не тримаємо. */
    public val isConfigured: Boolean

    public fun export(session: ExportSession): SinkResult
}

/**
 * Приймач Google Health (етап 5, друга частина; ADR Р9). Лише інтерфейс: мережевого коду ще немає —
 * що потрібно від замовника, див. docs/dev/export.md.
 *
 * Вимоги до реалізації:
 * - OAuth 2.0 через системний браузер (Chrome) з PKCE; токен оновлення — у зашифрованому сховищі
 *   профілю (Android Keystore), ніколи в логах, prefs відкритим текстом чи в репозиторії;
 * - вхід і вихід — лише дією людини; [signOut] відкликає токен і стирає його локально;
 * - TLS — через той самий набір довірених коренів, що й OTA (Android 6 не має ISRG Root X1).
 */
public interface HealthSink : HistorySink {
    public enum class Authorization { SIGNED_OUT, SIGNED_IN, EXPIRED }

    public val authorization: Authorization

    /** Області доступу OAuth, які приймач просить (для екрана згоди й документації). */
    public val scopes: List<String>

    /** Вийти: відкликати токен у сервісу (якщо є мережа) і стерти локально. */
    public fun signOut()
}
