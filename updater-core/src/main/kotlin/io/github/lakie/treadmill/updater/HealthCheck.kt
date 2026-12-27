package io.github.lakie.treadmill.updater

/**
 * Відкат після невдалого оновлення (ADR 0001, Р7.7). Стан зберігає `:updater` (переживає
 * перезапуск); час — настінний (мс), бо пристрій може перезавантажитись під час перевірки.
 */
public data class PendingInstall(
    val packageName: String,
    val newVersionCode: Int,
    val previousVersionCode: Int?,
    /** Шлях до збереженого попереднього APK або `null`, якщо відкочуватись нема на що. */
    val previousApkPath: String?,
    val installedAtMillis: Long,
    /** Скільки разів нова версія стартувала без сигналу «здоровий». */
    val startsWithoutHealth: Int = 0,
)

public sealed class HealthVerdict {
    public data object Waiting : HealthVerdict()

    public data object Healthy : HealthVerdict()

    /** Нова версія не підтвердила здоров'я: ставимо попередню з `-d` і позначаємо нову поганою. */
    public data class RollBack(val apkPath: String, val badVersionCode: Int, val reason: String) : HealthVerdict()

    /** Треба відкотитись, але доріжка не в спокої — відкат відкладено, очікування триває. */
    public data class RollBackDeferred(val badVersionCode: Int, val reason: String) : HealthVerdict()

    /** Нова версія так і не встановилась — прибрати запис, нічого не відкочувати. */
    public data class NotInstalled(val reason: String) : HealthVerdict()

    /** Треба відкотитись, але немає попереднього APK — лише запис у журнал і сторінка `:updater`. */
    public data class CannotRollBack(val badVersionCode: Int, val reason: String) : HealthVerdict()
}

public object HealthCheck {
    public const val DEFAULT_TIMEOUT_MILLIS: Long = 3 * 60 * 1000L
    public const val MAX_STARTS_WITHOUT_HEALTH: Int = 3

    public fun evaluate(
        pending: PendingInstall,
        nowMillis: Long,
        /** versionCode, від якого прийшов сигнал «здоровий», або `null`. */
        healthyVersionCode: Int?,
        /** Фактично встановлений versionCode. */
        installedVersionCode: Int?,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): HealthVerdict {
        if (healthyVersionCode == pending.newVersionCode && installedVersionCode == pending.newVersionCode) {
            return HealthVerdict.Healthy
        }
        if (installedVersionCode != pending.newVersionCode) {
            // pm відмовив або встановлення перервалось: стоїть інша версія, відкочувати нічого.
            return HealthVerdict.NotInstalled("очікувалась ${pending.newVersionCode}, встановлено $installedVersionCode")
        }
        val reason = when {
            pending.startsWithoutHealth >= MAX_STARTS_WITHOUT_HEALTH -> "падає в циклі (${pending.startsWithoutHealth} стартів)"
            // Годинник пішов назад (планшет без мережі після перезавантаження) — не відкочуємо через це;
            // `:updater` переставляє installedAtMillis на поточний час і чекає далі.
            nowMillis < pending.installedAtMillis -> return HealthVerdict.Waiting
            nowMillis - pending.installedAtMillis >= timeoutMillis -> "немає сигналу «здоровий» за ${timeoutMillis / 1000} с"
            else -> return HealthVerdict.Waiting
        }
        val path = pending.previousApkPath
        return if (path != null) {
            HealthVerdict.RollBack(path, pending.newVersionCode, reason)
        } else {
            HealthVerdict.CannotRollBack(pending.newVersionCode, reason)
        }
    }
}

/** Команди тихого встановлення (ADR 0001, Р7.5 a). Виконуються через `su`; шлях перевіряється. */
public object InstallCommands {
    private val SAFE_PATH = Regex("/[A-Za-z0-9._/-]+\\.apk")

    /** `su 0 pm install -r [-d] <path>` як argv для `ProcessBuilder`. */
    public fun install(apkPath: String, allowDowngrade: Boolean = false): List<String> {
        require(SAFE_PATH.matches(apkPath) && ".." !in apkPath) { "недопустимий шлях APK: $apkPath" }
        val pm = buildString {
            append("pm install -r ")
            if (allowDowngrade) append("-d ")
            append(apkPath)
        }
        return listOf("su", "0", "sh", "-c", pm)
    }

    /** `pm` пише `Success` у stdout при успіху. */
    public fun isSuccess(output: String): Boolean = output.lineSequence().any { it.trim() == "Success" }
}
