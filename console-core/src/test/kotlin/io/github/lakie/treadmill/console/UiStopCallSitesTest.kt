package io.github.lakie.treadmill.console

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Інваріант Р1 у коді `:app` (у JVM-тестах він не компілюється, тож перевіряємо джерела).
 *
 * Перша лінія — компіляція: `ConsoleRuntime.stop` вимагає `HumanTap`, а той має приватний
 * конструктор і з'являється лише в обробнику натискання (`View.onHumanTap`). Цей тест — друга:
 * 1. будь-який виклик чи посилання `stop(` / `::stop` в усьому `app/` має стояти на рядку з
 *    маркером `// STOP-ALLOWED:`, **рівно одне входження на рядок** (другий `stop(` у вже
 *    позначеному рядку інакше пройшов би непоміченим), і кількість входжень по файлах зафіксована;
 * 2. тіла всіх `override fun on…` в `app/` (колбеки життєвого циклу, сервісів, слухачів) не
 *    містять `stop(` / `::stop` взагалі, навіть з маркером.
 */
class UiStopCallSitesTest {
    private val root = File("../app/src/main/kotlin/io/github/lakie/treadmill/app")
    // Зокрема назва в зворотних лапках: s.`stop`(t), ::`stop` (BUG-19).
    private val use = Regex("""\b`?stop`?\s*\(|::\s*`?stop\b""")
    private val marker = "// STOP-ALLOWED:"
    private val declaration = Regex("""\bfun\s+`?stop`?\s*\(""")

    private val allowed = mapOf(
        "console/ConsoleRuntime.kt" to 1, // stop(tap: HumanTap) → ITreadmill.stop
        "ui/Shell.kt" to 1, // «Стоп» нижньої смуги
        "ui/Layers.kt" to 2, // «Скасувати» на відліку і в банері «Старт від …»
        "panel/PanelService.kt" to 2, // «Стоп» тонкої панелі і «■» на язичку
        "service/TreadmillService.kt" to 1, // реалізація AIDL ITreadmill.stop для клієнтів
    )

    private fun sources(): Map<String, List<String>> {
        assertTrue(root.isDirectory, "немає ${root.absolutePath}")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readLines() }
    }

    private fun isComment(line: String) = line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    @Test
    fun `every stop call or reference is on an allowed line and the list is fixed`() {
        val unmarked = ArrayList<String>()
        val marked = HashMap<String, Int>()
        for ((file, lines) in sources()) {
            lines.forEachIndexed { i, line ->
                if (isComment(line)) return@forEachIndexed
                // Кожне входження, не рядок; рядок коментаря після коду теж рахуємо, якщо там є код.
                // Оголошення `fun stop(` — не виклик: на рядку з ним рахуємо лише виклики.
                val n = use.findAll(line.substringBefore("//").replace(declaration, "")).count()
                if (n == 0) return@forEachIndexed
                if (!line.contains(marker)) {
                    unmarked += "$file:${i + 1}: ${line.trim()}"
                    return@forEachIndexed
                }
                if (n != 1) unmarked += "$file:${i + 1}: $n входження stop в одному рядку STOP-ALLOWED"
                marked.merge(file, n, Int::plus)
            }
        }
        assertEquals(emptyList(), unmarked, "stop без маркера")
        assertEquals(allowed, marked)
    }

    @Test
    fun `no override fun on-callback in app contains stop`() {
        val bad = ArrayList<String>()
        var checked = 0
        for ((file, lines) in sources()) {
            val text = lines.joinToString("\n")
            for (m in Regex("""override\s+fun\s+(on\w+)\s*\(""").findAll(text)) {
                checked++
                val body = bodyAfter(text, m.range.last)
                val code = body.lines().filterNot(::isComment).joinToString("\n") { it.substringBefore("//") }
                if (use.containsMatchIn(code)) bad += "$file: ${m.groupValues[1]}"
            }
        }
        assertTrue(checked >= 10, "знайдено лише $checked колбеків — регулярка зламалась?")
        assertEquals(emptyList(), bad)
    }

    @Test
    fun `STOP buttons accept a tap even under another window, nothing clicks buttons programmatically`() {
        val src = sources()
        val tap = src.getValue("ui/HumanTap.kt").joinToString("\n")
        assertTrue(tap.contains("fun View.onHumanTap(filterObscured: Boolean = false,"), "типово фільтр вимкнено")
        assertTrue(tap.contains("filterTouchesWhenObscured = filterObscured"))
        val bad = ArrayList<String>()
        var stopTaps = 0
        for ((file, lines) in src) {
            lines.forEachIndexed { i, line ->
                if (isComment(line)) return@forEachIndexed
                val code = line.substringBefore("//")
                // Toast чи інше вікно над кнопкою не має з'їсти STOP (API 23 відкидає такі дотики).
                if (line.contains(marker) && line.contains("onHumanTap")) {
                    stopTaps++
                    if (Regex("""filterObscured\s*=\s*true|filterTouchesWhenObscured\s*=\s*true""").containsMatchIn(code)) bad += "$file:${i + 1}: STOP з фільтром"
                }
                // Програмне «натискання» підробило б дотик людини.
                if (Regex("""\b(performClick|callOnClick)\s*\(""").containsMatchIn(code)) bad += "$file:${i + 1}: ${line.trim()}"
            }
        }
        assertEquals(4, stopTaps, "«Стоп», «■», «Скасувати» ×2")
        assertEquals(emptyList(), bad)
    }

    @Test
    fun `a HumanTap is never stored to be replayed later`() {
        val stored = ArrayList<String>()
        for ((file, lines) in sources()) {
            lines.forEachIndexed { i, line ->
                if (isComment(line)) return@forEachIndexed
                val code = line.substringBefore("//")
                if (Regex("""\b(var|val)\s+\w+\s*:\s*HumanTap""").containsMatchIn(code) || Regex("""=\s*tap\b""").containsMatchIn(code) ||
                    Regex("""\b(var|val)\s+\w+\s*=\s*\w*[Tt]ap\b""").containsMatchIn(code)
                ) {
                    stored += "$file:${i + 1}: ${line.trim()}"
                }
            }
        }
        assertEquals(emptyList(), stored)
    }

    @Test
    fun `HumanTap can be created only inside a click listener`() {
        val src = sources()
        val tap = src.getValue("ui/HumanTap.kt").joinToString("\n")
        assertTrue(tap.contains("class HumanTap private constructor()"))
        assertTrue(Regex("""setOnClickListener \{ block\(HumanTap\(\)\) \}""").containsMatchIn(tap))
        val creators = src.filter { (f, lines) -> f != "ui/HumanTap.kt" && lines.any { Regex("""\bHumanTap\(\)""").containsMatchIn(it) } }
        assertEquals(emptySet(), creators.keys)
        assertTrue(src.getValue("console/ConsoleRuntime.kt").any { it.contains("fun stop(tap: HumanTap)") })
    }

    /** Тіло функції: від `(` параметрів — до кінця `{…}` за балансом дужок, або вираз `= …` до кінця рядка. */
    private fun bodyAfter(text: String, from: Int): String {
        var i = from
        var paren = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '(') paren++
            if (c == ')') paren--
            if (paren == 0 && (c == '{' || c == '=')) break
            i++
        }
        if (i >= text.length) return ""
        if (text[i] == '=') return text.substring(i, text.indexOf('\n', i).let { if (it < 0) text.length else it })
        var depth = 0
        val start = i
        while (i < text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') {
                depth--
                if (depth == 0) return text.substring(start, i + 1)
            }
            i++
        }
        return text.substring(start)
    }
}
