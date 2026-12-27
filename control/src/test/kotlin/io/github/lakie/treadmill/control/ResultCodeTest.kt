package io.github.lakie.treadmill.control

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Коди результатів `ResultCode` (:control) і `TreadmillApi.RESULT_*` (:api, Android-бібліотека,
 * у JVM-тестах недоступна) мусять збігатися: їх бачать сторонні клієнти.
 */
class ResultCodeTest {
    @Test
    fun `result codes match the public api constants`() {
        val source = File("../api/src/main/kotlin/io/github/lakie/treadmill/api/TreadmillApi.kt").readText()
        val api = Regex("""const val RESULT_([A-Z_]+) = (\d+)""").findAll(source).associate { it.groupValues[1] to it.groupValues[2].toInt() }
        val core = ResultCode::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
            .associate { it.name to it.getInt(null) }
        assertTrue(api.isNotEmpty())
        assertEquals(core.toSortedMap(), api.toSortedMap())
    }
}
