package io.github.lakie.treadmill.console

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Інваріант Р1 на рівні Android-коду консолі (`:app`, у JVM-тестах не компілюється): STOP
 * викликається лише з обробників кнопок «Стоп» / «Скасувати» і з порту [TreadmillPort] у
 * `ConsoleRuntime`. Будь-який новий виклик `stop(` у UI — свідоме рішення, яке має пройти цей тест.
 */
class UiStopCallSitesTest {
    private val root = File("../app/src/main/kotlin/io/github/lakie/treadmill/app")

    /** Файл → скільки викликів STOP дозволено, і всі вони — в обробниках кнопок. */
    private val allowed = mapOf(
        "ui/Shell.kt" to 1, // «Стоп» на нижній смузі
        "ui/Layers.kt" to 2, // «Скасувати» на відліку і в банері «Старт від …»
        "panel/PanelService.kt" to 1, // «Стоп» тонкої панелі
        "console/ConsoleRuntime.kt" to 1, // TreadmillPort.stop → ITreadmill.stop
    )

    @Test
    fun `STOP is called only from the stop and cancel buttons`() {
        assertTrue(root.isDirectory, "немає ${root.absolutePath}")
        val calls = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { f ->
            val code = f.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            f.relativeTo(root).invariantSeparatorsPath to code.count { Regex("""\.stop\((t)?\)""").containsMatchIn(it) }
        }.filterValues { it > 0 }
        assertEquals(allowed, calls)
    }

    @Test
    fun `lifecycle callbacks of the console never call stop`() {
        val main = File(root, "MainActivity.kt").readText()
        for (cb in listOf("onStop", "onDestroy", "onPause", "onNewIntent", "onBackPressed", "onTrimMemory")) {
            val body = Regex("""override fun $cb\([^)]*\)[^{]*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(main)?.groupValues?.get(1) ?: continue
            assertTrue(!body.contains("stop("), "$cb містить stop(")
        }
        val panel = File(root, "panel/PanelService.kt").readText()
        val finished = Regex("""private fun finished\(\) \{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(panel)?.groupValues?.get(1).orEmpty()
        assertTrue(finished.isNotEmpty() && !finished.contains("stop("), "кінець тренування поверх застосунку — лише PAUSE медіа")
    }
}
