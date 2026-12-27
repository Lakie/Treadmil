package io.github.lakie.treadmill.console

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Затінення в анонімних об'єктах `:app` (у JVM-тестах він не компілюється, тож перевіряємо джерела).
 *
 * Регресія з R804: у `object : ITreadmillListener.Stub()` виклик `main.post { onState(s) }` мав
 * піти в приватний `ConsoleRuntime.onState`, а пішов в `onState` самого Stub — той постив себе
 * безкінечно, UI не отримував стану. У тілі анонімного `object : …` неуточнений виклик методу з
 * тим самим ім'ям, що й його `override fun`, заборонений: пишіть `this@Outer.name(…)` або
 * перейменуйте зовнішній метод.
 */
class ShadowedCallsTest {
    private val root = File("../app/src/main/kotlin/io/github/lakie/treadmill/app")

    @Test
    fun `no anonymous object calls its own override by an unqualified name`() {
        assertTrue(root.isDirectory, "немає ${root.absolutePath}")
        val bad = ArrayList<String>()
        var objects = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val rel = f.relativeTo(root).invariantSeparatorsPath
            val text = f.readLines().joinToString("\n") { line ->
                val t = line.trimStart()
                if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) "" else line.substringBefore("// ")
            }
            for (m in Regex("""\bobject\s*:\s*[\w.<>, ()]+?\{""").findAll(text)) {
                val block = block(text, m.range.last)
                val overrides = Regex("""override\s+fun\s+(\w+)\s*\(""").findAll(block).map { it.groupValues[1] }.toSet()
                if (overrides.isEmpty()) continue
                objects++
                for (name in overrides) {
                    for (call in Regex("""(?<![.\w`])$name\s*\(""").findAll(block)) {
                        val lineStart = block.lastIndexOf('\n', call.range.first) + 1
                        val line = block.substring(lineStart, block.indexOf('\n', call.range.first).let { if (it < 0) block.length else it })
                        if (Regex("""\bfun\s+$name\s*\(""").containsMatchIn(line)) continue
                        bad += "$rel: object ${m.value.trim()} … $name(  ← ${line.trim()}"
                    }
                }
            }
        }
        assertTrue(objects >= 5, "знайдено лише $objects анонімних об'єктів — регулярка зламалась?")
        assertEquals(emptyList(), bad)
    }

    @Test
    fun `the scanner catches the R804 regression`() {
        val sample = """
            private val stateListener = object : ITreadmillListener.Stub() {
                override fun onState(s: TreadmillState?) {
                    if (s != null) main.post { onState(s) }
                }
            }
        """.trimIndent()
        val m = Regex("""\bobject\s*:\s*[\w.<>, ()]+?\{""").find(sample)!!
        val body = block(sample, m.range.last)
        assertTrue(Regex("""(?<![.\w`])onState\s*\(""").findAll(body).any { !it.value.startsWith("fun") && !body.substring(0, it.range.first).endsWith("fun ") })
    }

    private fun block(text: String, open: Int): String {
        var depth = 0
        var i = open
        while (i < text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') {
                depth--
                if (depth == 0) return text.substring(open, i + 1)
            }
            i++
        }
        return text.substring(open)
    }
}
