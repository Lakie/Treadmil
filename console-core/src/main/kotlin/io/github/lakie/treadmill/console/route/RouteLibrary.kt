package io.github.lakie.treadmill.console.route

/**
 * Необов'язковий `назва.json` поруч із відео й треком:
 * ```json
 * {"title": "Карпати, Говерла", "description": "…", "videoOffsetSec": 12.5}
 * ```
 * [videoOffsetSec] — секунда відео, на якій записано **першу точку треку** (може бути від'ємною:
 * відео ввімкнули пізніше за трек). Невідомі поля ігноруються, кривий файл — як відсутній.
 */
public data class RouteSidecar(
    val title: String? = null,
    val description: String? = null,
    val videoOffsetSec: Double = 0.0,
) {
    public companion object {
        public const val MAX_CHARS: Int = 64 * 1024
        public const val MAX_TITLE: Int = 120
        private const val MAX_DESCRIPTION = 2_000
        private const val MAX_OFFSET_SEC = 24 * 3600.0

        /** null — файл не JSON-об'єкт; поля з невірним типом пропускаються. */
        public fun parse(text: String): RouteSidecar? {
            if (text.length > MAX_CHARS) return null
            val obj = MiniJson.parseObject(text) ?: return null
            val offset = (obj["videoOffsetSec"] as? Double)?.takeIf { it.isFinite() && kotlin.math.abs(it) <= MAX_OFFSET_SEC } ?: 0.0
            return RouteSidecar(
                title = (obj["title"] as? String)?.let(::clean)?.take(MAX_TITLE)?.takeIf { it.isNotBlank() },
                description = (obj["description"] as? String)?.let(::clean)?.take(MAX_DESCRIPTION)?.takeIf { it.isNotBlank() },
                videoOffsetSec = offset,
            )
        }

        private fun clean(s: String): String = s.filter { it >= ' ' || it == '\n' }.trim()
    }
}

/**
 * Знайдений на флешці маршрут: трек обов'язковий, відео й `json` — ні. Шляхи — як дав той, хто
 * перелічував теку (у `:app` — абсолютні шляхи файлів).
 */
public data class RouteFiles(
    val baseName: String,
    val track: String,
    val format: TrackFormat,
    val video: String?,
    val sidecar: String?,
    /** Обкладинка `назва.jpg`/`.png`, якщо поклали поруч. */
    val cover: String?,
) {
    /** Стабільний ідентифікатор для історії й Ghost Runner: `route:<назва файлу>`. */
    val id: String get() = ROUTE_ID_PREFIX + baseName

    public companion object {
        public const val ROUTE_ID_PREFIX: String = "route:"
    }
}

/**
 * Пошук маршрутів у теці: пари `назва.mp4` + `назва.gpx` (або `.tcx`), необов'язково `назва.json`
 * і `назва.jpg`. Назви порівнюються без регістру. Трек без відео — теж маршрут (лише нахил).
 */
public object RouteLibrary {
    /** Типова тека на флешці. */
    public const val FOLDER: String = "Routes"
    public const val MAX_ROUTES: Int = 500

    public val VIDEO_EXTENSIONS: Set<String> = setOf("mp4", "m4v", "mkv", "webm", "mov", "3gp", "ts")
    private val COVER_EXTENSIONS = setOf("jpg", "jpeg", "png")

    /** [paths] — файли однієї теки (шлях або назва). Порядок результату — за назвою. */
    public fun pair(paths: List<String>): List<RouteFiles> {
        data class Group(val tracks: MutableList<String> = ArrayList(), var video: String? = null, var sidecar: String? = null, var cover: String? = null)
        val groups = LinkedHashMap<String, Group>()
        val display = HashMap<String, String>()
        for (p in paths) {
            val name = p.substringAfterLast('/').substringAfterLast('\\')
            if (name.startsWith(".")) continue // ._назва з macOS і приховані
            val dot = name.lastIndexOf('.')
            if (dot <= 0) continue
            val base = name.substring(0, dot)
            val ext = name.substring(dot + 1).lowercase()
            val key = base.lowercase()
            val g = groups.getOrPut(key) { Group() }
            display.putIfAbsent(key, base)
            when {
                TrackParser.formatOf(name) != null -> g.tracks += p
                ext in VIDEO_EXTENSIONS -> if (g.video == null || ext == "mp4") g.video = p
                ext == "json" -> g.sidecar = p
                ext in COVER_EXTENSIONS -> if (g.cover == null) g.cover = p
            }
        }
        return groups.entries.mapNotNull { (key, g) ->
            // GPX надійніший за TCX (позиції є завжди): якщо лежать обидва — беремо GPX.
            val track = g.tracks.minByOrNull { if (TrackParser.formatOf(it) == TrackFormat.GPX) 0 else 1 } ?: return@mapNotNull null
            RouteFiles(display.getValue(key), track, TrackParser.formatOf(track)!!, g.video, g.sidecar, g.cover)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.baseName }).take(MAX_ROUTES)
    }
}

/**
 * Найменший JSON для `назва.json`: об'єкт верхнього рівня з рядками, числами (як Double),
 * true/false/null; вкладені об'єкти й масиви пропускаються. Глибина вкладеності обмежена.
 */
internal object MiniJson {
    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?>? = try {
        val p = Parser(text)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (!p.atEnd()) null else v as? Map<String, Any?>
    } catch (_: IllegalArgumentException) {
        null
    }

    private class Parser(val s: String) {
        var i = 0

        fun atEnd() = i >= s.length

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(depth: Int): Any? {
            require(depth < 16) { "глибина" }
            require(i < s.length) { "кінець" }
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        fun obj(depth: Int): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') {
                i++
                return out
            }
            while (true) {
                ws()
                require(i < s.length && s[i] == '"') { "ключ" }
                val k = str()
                ws()
                require(i < s.length && s[i] == ':') { ":" }
                i++
                ws()
                val v = value(depth + 1)
                if (v !is Map<*, *> && v !is List<*>) out[k] = v
                ws()
                require(i < s.length) { "кінець" }
                if (s[i] == ',') {
                    i++
                    continue
                }
                require(s[i] == '}') { "}" }
                i++
                return out
            }
        }

        fun arr(depth: Int): List<Any?> {
            i++
            ws()
            if (i < s.length && s[i] == ']') {
                i++
                return emptyList()
            }
            while (true) {
                ws()
                value(depth + 1)
                ws()
                require(i < s.length) { "кінець" }
                if (s[i] == ',') {
                    i++
                    continue
                }
                require(s[i] == ']') { "]" }
                i++
                return emptyList()
            }
        }

        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                require(i < s.length) { "рядок" }
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(i < s.length) { "екранування" }
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                require(i + 4 <= s.length) { "\\u" }
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun lit(word: String, v: Any?): Any? {
            require(s.startsWith(word, i)) { word }
            i += word.length
            return v
        }

        fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDoubleOrNull() ?: throw IllegalArgumentException("число")
        }
    }
}
