package io.github.lakie.treadmill.console.voice

import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.export.SqlDb

/**
 * Налаштування голосу — у кожного профілю свої (таблиця `voice_setting`, ключ-значення).
 * Як інші додаткові таблиці: `CREATE TABLE IF NOT EXISTS` з `onOpen`, `user_version` лишається 1;
 * видалення профілю прибирає рядки каскадом. Гість — у пам'яті до перезапуску консолі.
 */
public class VoiceSettingsStore(private val db: SqlDb) {
    private var guest = VoiceSettings()

    public fun ensureTables() {
        db.exec(CREATE)
    }

    public fun get(profileId: Long): VoiceSettings {
        if (profileId == Profile.GUEST_ID) return guest
        val v = db.query("SELECT key, value FROM voice_setting WHERE profile_id = ?", listOf(profileId.toString())) { r ->
            (r.string(0) ?: "") to (r.string(1) ?: "")
        }.toMap()
        if (v.isEmpty()) return VoiceSettings()
        val d = VoiceSettings()
        return VoiceSettings(
            quiet = v[QUIET]?.let { it == "1" } ?: d.quiet,
            categories = v[CATEGORIES]?.let { s -> s.split(',').mapNotNull { VoiceCategory.parse(it.trim()) }.toSet() } ?: d.categories,
            volume = v[VOLUME]?.toIntOrNull()?.coerceIn(0, 100) ?: d.volume,
            language = VoiceLanguage.parse(v[LANGUAGE]),
            freeEveryMinutes = v[FREE_MINUTES]?.toIntOrNull()?.coerceIn(0, 60) ?: d.freeEveryMinutes,
        )
    }

    public fun save(profileId: Long, s: VoiceSettings) {
        if (profileId == Profile.GUEST_ID) {
            guest = s
            return
        }
        val rows = listOf(
            QUIET to if (s.quiet) "1" else "0",
            CATEGORIES to s.categories.sortedBy { it.ordinal }.joinToString(",") { it.code },
            VOLUME to s.volume.coerceIn(0, 100).toString(),
            LANGUAGE to s.language.code,
            FREE_MINUTES to s.freeEveryMinutes.coerceIn(0, 60).toString(),
        )
        db.inTransaction {
            rows.forEach { (k, value) ->
                db.exec("INSERT OR REPLACE INTO voice_setting (profile_id, key, value) VALUES (?, ?, ?)", listOf(profileId, k, value))
            }
        }
    }

    private companion object {
        const val QUIET = "quiet"
        const val CATEGORIES = "categories"
        const val VOLUME = "volume"
        const val LANGUAGE = "language"
        const val FREE_MINUTES = "free_minutes"

        const val CREATE = """CREATE TABLE IF NOT EXISTS voice_setting (
            profile_id INTEGER NOT NULL REFERENCES profile(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            value TEXT NOT NULL,
            PRIMARY KEY (profile_id, key)
        )"""
    }
}
