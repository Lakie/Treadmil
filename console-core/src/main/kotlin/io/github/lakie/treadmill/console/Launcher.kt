package io.github.lakie.treadmill.console

/**
 * Плитка лаунчера (специфікація 5.1). Список — з конфігурації (ресурс `launcher_tiles`), рядок:
 * `id|підпис|пакет|url|примітка`. Порожній пакет з id `all_apps` — «Усі застосунки».
 */
public data class LauncherTile(
    val id: String,
    val label: String,
    val packageName: String?,
    /** Відкрити цей URL у [packageName] (YouTube → Chrome на m.youtube.com). */
    val url: String?,
    /** Жовтий підпис, напр. «у Chrome · може не працювати». */
    val note: String?,
) {
    val isAllApps: Boolean get() = id == ALL_APPS

    public companion object {
        public const val ALL_APPS: String = "all_apps"

        public fun parse(lines: List<String>): List<LauncherTile> = lines.mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
            val p = line.split('|').map { it.trim() }
            if (p.size < 2 || p[0].isEmpty() || p[1].isEmpty()) return@mapNotNull null
            val url = p.getOrNull(3)?.ifEmpty { null }
            // Лише https — щоб конфігурація не відкривала довільні схеми (intent:, file:).
            if (url != null && !url.startsWith("https://")) return@mapNotNull null
            LauncherTile(p[0], p[1], p.getOrNull(2)?.ifEmpty { null }, url, p.getOrNull(4)?.ifEmpty { null })
        }
    }
}

/** Привітання за часом доби (5.1, розділ 8). */
public object Greeting {
    public fun forHour(hour: Int): String = when (hour) {
        in 5..11 -> "Доброго ранку"
        in 12..17 -> "Добрий день"
        in 18..22 -> "Добрий вечір"
        else -> "Доброї ночі"
    }
}

/** Швидкий старт (5.1): Ходьба 4,0 · 0 %, Підйом 5,0 · 6 %, Біг 8,0 · 1 %. */
public data class QuickStart(val name: String, val speedTenthsKmh: Int, val inclinePercent: Int) {
    public companion object {
        public val DEFAULTS: List<QuickStart> = listOf(
            QuickStart("Ходьба", 40, 0),
            QuickStart("Підйом", 50, 6),
            QuickStart("Біг", 80, 1),
        )
    }
}
