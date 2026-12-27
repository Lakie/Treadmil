package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.link.CommandResult

/**
 * Хто викликає сервіс. Android-обгортка заповнює це з `Binder.getCallingUid()`:
 * пакет за uid і SHA-256 його сертифікатів підпису.
 *
 * @property hasSignaturePermission викликач має наш signature-дозвіл (`…permission.TREADMILL_ADMIN`).
 */
public data class Caller(
    val uid: Int,
    val packageName: String,
    val certSha256: Set<String>,
    val hasSignaturePermission: Boolean = false,
)

/** Роль клієнта. UI і PROGRAM доступні лише нашим застосункам; сторонні — завжди EXTERNAL. */
public enum class ClientRole { UI, PROGRAM, EXTERNAL }

/**
 * Дозволи стороннього застосунку (ADR 0001, Р3a): видаються окремо, на пару пакет + сертифікат.
 * [HISTORY] — читання історії тренувань через `HistoryProvider` (рішення замовника: лише зі згоди
 * на консолі, як і керування).
 */
public enum class Capability { CONTROL, START, HISTORY }

/**
 * Коди результатів `ITreadmill`. Ті самі числа — у `:api` (`TreadmillApi.RESULT_*`); збіг
 * перевіряє `ResultCodeTest`.
 */
public object ResultCode {
    public const val OK: Int = 0
    public const val NO_LINK: Int = 1
    public const val NOT_IDLE: Int = 2
    public const val NOT_MOVING: Int = 3
    public const val KEY_REMOVED: Int = 4
    public const val BUSY: Int = 5
    public const val PAUSED: Int = 6
    public const val NOT_ALLOWED: Int = 7
    public const val CLOSED: Int = 8

    /** Потрібна згода людини на консолі; запит показано, повторіть дію після згоди. */
    public const val NEEDS_CONSENT: Int = 9
    public const val INVALID_TOKEN: Int = 10

    /** Доріжка не в спокої — `prepareForUpdate` відхилено. */
    public const val NOT_SAFE: Int = 11

    /** Сервіс зараз без лінку (перемикання транспорту, оновлення). */
    public const val UNAVAILABLE: Int = 12

    /** Запит згоди в черзі: покажемо на консолі, коли полотно зупиниться. */
    public const val NEEDS_CONSENT_LATER: Int = 13

    /** Забагато токенів від одного uid. */
    public const val LIMIT: Int = 14

    /** Ліміт профілю не дає виконати команду (вище не можна, а знижувати без запиту не будемо). */
    public const val PROFILE_LIMIT: Int = 15

    public fun of(result: CommandResult): Int = when (result) {
        CommandResult.ACCEPTED -> OK
        CommandResult.REJECTED_NO_LINK -> NO_LINK
        CommandResult.REJECTED_NOT_IDLE -> NOT_IDLE
        CommandResult.REJECTED_NOT_MOVING -> NOT_MOVING
        CommandResult.REJECTED_KEY_REMOVED -> KEY_REMOVED
        CommandResult.REJECTED_BUSY -> BUSY
        CommandResult.REJECTED_PAUSED -> PAUSED
        CommandResult.REJECTED_NOT_ALLOWED -> NOT_ALLOWED
        CommandResult.REJECTED_CLOSED -> CLOSED
        CommandResult.REJECTED_PROFILE_LIMIT -> PROFILE_LIMIT
    }
}

/** Результат `requestControl`: токен (> 0) або код відмови. */
public data class TokenResult(val token: Long, val code: Int) {
    public companion object {
        public fun rejected(code: Int): TokenResult = TokenResult(0, code)
    }
}

/** Запит згоди на консолі: «<застосунок> хоче керувати / запускати доріжку». */
public data class ConsentRequest(
    val id: Long,
    val packageName: String,
    val certSha256: Set<String>,
    val capability: Capability,
)

/** Сховище виданих дозволів. Ключ — пакет **і** точний набір сертифікатів. */
public interface GrantStore {
    public fun granted(packageName: String, certSha256: Set<String>): Set<Capability>

    public fun grant(packageName: String, certSha256: Set<String>, capability: Capability)

    /** Відкликати дозвіл пакета (з будь-яким сертифікатом). */
    public fun revoke(packageName: String, capability: Capability)

    /** Пакети з виданими дозволами (для сторінки «Дозволи застосунків»). */
    public fun grantedPackages(): Map<String, Set<Capability>> = emptyMap()
}

/** [GrantStore] у пам'яті — для тестів; на планшеті — SharedPreferences процесу сервісу. */
public class MemoryGrantStore : GrantStore {
    private val grants = HashMap<String, MutableSet<Capability>>()

    @Synchronized
    override fun granted(packageName: String, certSha256: Set<String>): Set<Capability> =
        grants[GrantKeys.key(packageName, certSha256)]?.toSet().orEmpty()

    @Synchronized
    override fun grant(packageName: String, certSha256: Set<String>, capability: Capability) {
        grants.getOrPut(GrantKeys.key(packageName, certSha256)) { HashSet() } += capability
    }

    @Synchronized
    override fun revoke(packageName: String, capability: Capability) {
        grants.filterKeys { GrantKeys.packageOf(it) == packageName }.values.forEach { it -= capability }
    }

    @Synchronized
    override fun grantedPackages(): Map<String, Set<Capability>> = GrantKeys.byPackage(grants)
}

/** Ключ дозволу: `пакет|sha1,sha2` (сертифікати відсортовано). Застосунок з іншим підписом — інший ключ. */
public object GrantKeys {
    public fun key(packageName: String, certSha256: Set<String>): String =
        packageName + "|" + certSha256.map { it.lowercase() }.sorted().joinToString(",")

    public fun packageOf(key: String): String = key.substringBefore('|')

    /** Дозволи за пакетом (об'єднання за всіма сертифікатами), без порожніх. */
    public fun byPackage(grants: Map<String, Set<Capability>>): Map<String, Set<Capability>> {
        val out = LinkedHashMap<String, MutableSet<Capability>>()
        for ((key, caps) in grants) if (caps.isNotEmpty()) out.getOrPut(packageOf(key)) { LinkedHashSet() } += caps
        return out
    }
}
