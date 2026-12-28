package io.github.lakie.treadmill.updater

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Сторож (`docs/dev/auto-update.md`): агент оновлень і автооновлення ніколи не керують доріжкою.
 * З `ITreadmill` дозволено лише стан і `prepareForUpdate` (сервіс сам перевіряє спокій і закриває
 * порт без STOP); жодних кадрів команд.
 */
class UpdaterNoCommandsTest {
    private val allowed = setOf("getState", "prepareForUpdate", "apiVersion")

    @Test
    fun `updater sources call no treadmill command - only state and prepareForUpdate`() {
        val aidl = File("../api/src/main/aidl/io/github/lakie/treadmill/api/ITreadmill.aidl").readText()
        val methods = Regex("""^\s+\w+ (\w+)\(""", RegexOption.MULTILINE).findAll(aidl).map { it.groupValues[1] }.toSet()
        assertTrue("stop" in methods && "setSpeed" in methods, "AIDL прочитано: $methods")
        val forbidden = methods - allowed
        val sources = listOf(File("src/main/kotlin"), File("../updater/src/main/kotlin"))
            .flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(sources.any { it.name == "UpdateService.kt" } && sources.any { it.name == "AutoUpdatePolicy.kt" }, "обидва модулі перевірено")
        // `Thread.start()` без аргументів — не `ITreadmill.start(token, …)`.
        val call = Regex("""\.(\w+)\s*\((?!\))""")
        val problems = sources.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//")
                val bad = call.findAll(code).map { it.groupValues[1] }.filter { it in forbidden && !(it == "start" && code.contains("UpdateService.start(")) }.toList()
                val frame = code.contains("CommandFrame") || code.contains(".encode(")
                if (bad.isNotEmpty() || frame) "${f.name}:${i + 1}: ${line.trim()}" else null
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }
}
