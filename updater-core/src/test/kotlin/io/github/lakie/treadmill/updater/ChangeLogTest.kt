package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals

class ChangeLogTest {
    @Test
    fun `repeated checks with the same state write one line, every change writes again`() {
        val lines = ArrayList<String>()
        val log = ChangeLog { lines += it }
        repeat(10) { log.log("probe", "IDLE", "зонд порту: IDLE (байтів ${it * 100})") }
        assertEquals(listOf("зонд порту: IDLE (байтів 0)"), lines)
        log.log("probe", "MOVING", "зонд порту: MOVING")
        log.log("probe", "MOVING", "зонд порту: MOVING")
        log.log("probe", "error:EIO", "порт: EIO")
        log.log("probe", "IDLE", "зонд порту: IDLE")
        assertEquals(4, lines.size)
    }

    @Test
    fun `sources are tracked separately and reset forgets them`() {
        val lines = ArrayList<String>()
        val log = ChangeLog { lines += it }
        log.log("service", "a", "s1")
        log.log("probe", "a", "p1")
        log.log("service", "a", "s2")
        assertEquals(listOf("s1", "p1"), lines)
        log.reset()
        log.log("service", "a", "s3")
        assertEquals(listOf("s1", "p1", "s3"), lines)
    }
}
