package io.github.lakie.treadmill.updater

/** Що бачить `:updater` про доріжку (з `ITreadmill` або читанням порту; ADR 0001, Р7.4). */
public enum class TreadmillGate {
    /** Валідні кадри, полотно стоїть ≥ 3 с, швидкість 0, b5 = 0, сесії немає. */
    SAFE_IDLE,

    /** Рух, відлік, гальмування, подія або сесія — не ставимо. */
    BUSY,

    /** Кадрів немає зовсім (планшет на столі або обрив). */
    NO_FRAMES,
}

/** Що встановлено зараз. */
public data class InstalledState(
    /** versionCode встановленого пакета або `null`, якщо його немає. */
    val versionCode: Int?,
    val updaterVersionCode: Int,
    val dbVersion: Int,
    /** Версії, позначені поганими після відкату. */
    val badVersions: Set<Int> = emptySet(),
    val freeBytes: Long = Long.MAX_VALUE,
)

public sealed class UpdateDecision {
    public data object UpToDate : UpdateDecision()

    public data class Install(val asset: ManifestAsset, val versionCode: Int) : UpdateDecision()

    /** Ставити можна, але не зараз (рух, немає підтвердження) — повторити пізніше. */
    public data class Deferred(val reason: String) : UpdateDecision()

    /** Ця збірка не підходить — не ставити. */
    public data class Rejected(val reason: String) : UpdateDecision()
}

/**
 * Рішення «ставити / ні» для однієї ролі активу (ADR 0001, Р7.3–Р7.4). Підпис маніфесту й
 * канал уже перевірено ([ManifestVerifier], [OtaChannel.accepts]); sha256 перевіряється після
 * завантаження, а гейт — ще раз безпосередньо перед встановленням.
 */
public object UpdatePolicy {
    /** Запас вільного місця понад розмір APK (розпакування, dex-оптимізація). */
    public const val FREE_SPACE_FACTOR: Int = 3

    public fun decide(
        manifest: UpdateManifest,
        role: String,
        expectedPackage: String,
        installed: InstalledState,
        channel: OtaChannel,
        gate: TreadmillGate,
        /** Людина підтвердила на екрані (для `stable` і для `stable` без кадрів). */
        userConfirmed: Boolean,
    ): UpdateDecision {
        val asset = manifest.asset(role) ?: return UpdateDecision.Rejected("у маніфесті немає активу '$role'")
        if (asset.packageName != expectedPackage) {
            return UpdateDecision.Rejected("актив '$role' для пакета ${asset.packageName}, а очікується $expectedPackage")
        }
        val current = installed.versionCode
        if (current != null && manifest.versionCode <= current) return UpdateDecision.UpToDate
        if (manifest.versionCode in installed.badVersions) {
            return UpdateDecision.Rejected("версію ${manifest.versionCode} позначено поганою після відкату")
        }
        if (manifest.minUpdaterVersion > installed.updaterVersionCode) {
            return UpdateDecision.Rejected("потрібен новіший :updater (${manifest.minUpdaterVersion})")
        }
        if (installed.freeBytes < asset.size * FREE_SPACE_FACTOR) {
            return UpdateDecision.Deferred("мало місця: ${installed.freeBytes} байтів, потрібно ${asset.size * FREE_SPACE_FACTOR}")
        }
        return when (gate) {
            TreadmillGate.BUSY -> UpdateDecision.Deferred("доріжка не в спокої")
            TreadmillGate.NO_FRAMES -> when {
                channel is OtaChannel.Dev -> UpdateDecision.Install(asset, manifest.versionCode)
                userConfirmed -> UpdateDecision.Install(asset, manifest.versionCode)
                else -> UpdateDecision.Deferred("немає кадрів доріжки — потрібне підтвердження «доріжка стоїть»")
            }
            TreadmillGate.SAFE_IDLE -> when {
                channel is OtaChannel.Dev || userConfirmed -> UpdateDecision.Install(asset, manifest.versionCode)
                else -> UpdateDecision.Deferred("stable ставиться після підтвердження")
            }
        }
    }
}
