package io.github.lakie.treadmill.updater

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

class FreeSpaceTest {
    @Test
    fun `a work dir that does not exist yet is created and measured, not reported as 0 bytes`() {
        val tmp = Files.createTempDirectory("ota-space").toFile()
        val work = File(tmp, "files/ota")
        assertTrue(!work.exists())
        assertTrue(work.usableSpace == 0L, "сам File.usableSpace для неіснуючого — 0 (причина бага)")
        val free = FreeSpace.of(work)
        assertTrue(free > 0, "вільне місце $free")
        assertTrue(work.isDirectory, "каталог створено")
    }

    @Test
    fun `when the dir cannot be created the nearest existing parent is measured`() {
        val tmp = Files.createTempDirectory("ota-space").toFile()
        val blocker = File(tmp, "file").apply { writeText("x") } // файл на місці каталогу
        val free = FreeSpace.of(File(blocker, "ota"))
        assertTrue(free > 0, "вільне місце $free")
    }
}
