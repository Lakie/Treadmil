package io.github.lakie.treadmill.console.route

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Сторожі підключення маршрутів у `:app`: жодної швидкості, старту чи STOP від маршруту. */
class RouteWiringTest {
    private val app = File("../app/src/main/kotlin/io/github/lakie/treadmill/app")

    private fun code(f: File) = f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")

    @Test
    fun `route files of the app never command speed, start or stop`() {
        val files = listOf("console/RouteRuntime.kt", "ui/RoutesView.kt", "ui/RouteViews.kt").map { File(app, it) }
        assertTrue(files.all { it.exists() }, "файли маршрутів у :app")
        val forbidden = Regex("""ITreadmill|TreadmillPort|ProgramPort|setSpeed|\bstart\(|\bstop\(|CommandFrame|TreadmillLink|\.controller\b|startProgram|startWorkout""")
        for (f in files) assertNull(forbidden.find(code(f))?.value, "${f.name}: маршрут не керує швидкістю й не зупиняє")
    }

    @Test
    fun `the route port in ConsoleRuntime has only setIncline and release`() {
        val src = code(File(app, "console/ConsoleRuntime.kt"))
        val at = src.indexOf("object : RouteInclinePort")
        assertTrue(at > 0, "порт маршруту в ConsoleRuntime")
        val block = src.substring(at, src.indexOf("\n        },", at))
        val overrides = Regex("""override fun (\w+)""").findAll(block).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("setIncline", "release"), overrides)
        assertTrue("s.setIncline(" in block)
        assertTrue(Regex("""s\.(setSpeed|start|stop)\(""").find(block) == null)
    }
}
