package io.github.lakie.treadmill.usbmedia

import org.junit.jupiter.api.Disabled
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло): медіа з флешки (1a9ca47, 83e57f3) — сортування як повний порядок, черга при
 * вийманні носія, злиття томів, зупинка лише того, що грає.
 *
 * Тести з `@Disabled("BUG-…")` падають на e57be88; опис і кроки — у звіті QA.
 */
class QaUsbMediaTest {
    private fun node(name: String, dir: Boolean = false) = MediaNode("/usb/$name", name, dir, if (dir) null else MediaFilter.kindOf(name))

    @Test
    fun `name order is a total order - antisymmetric and transitive on random Ukrainian, Latin and ASCII digit names`() {
        val alphabet = "aAbBzZ0019 _-.абвгґдеєжзиіїйюяАБҐЄІЇЯёЁэЭыъ"
        val rnd = Random(7)
        val names = (1..300).map { (1..rnd.nextInt(1, 7)).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("") }.distinct()
        val nodes = names.map { node(it) } + names.take(40).map { node(it, dir = true) }
        for (a in nodes) for (b in nodes) {
            val ab = Integer.signum(NameOrder.compare(a, b))
            val ba = Integer.signum(NameOrder.compare(b, a))
            assertEquals(-ab, ba, "«${a.name}» / «${b.name}»")
            if (a != b) assertTrue(ab != 0, "різні назви не рівні: «${a.name}» / «${b.name}»")
        }
        val sample = nodes.shuffled(rnd).take(70)
        for (a in sample) for (b in sample) for (c in sample) {
            if (NameOrder.compare(a, b) < 0 && NameOrder.compare(b, c) < 0) assertTrue(NameOrder.compare(a, c) < 0, "«${a.name}» < «${b.name}» < «${c.name}»")
        }
        // TimSort падає на порушенні контракту.
        repeat(20) { nodes.shuffled(Random(it)).sortedWith(NameOrder) }
    }

    @Test
    @Disabled("BUG-34: NameOrder нетранзитивний для не-ASCII цифр (Character.isDigit): «٣» < «1٤» < «z», але «٣» > «z»")
    fun `BUG-34 name order stays transitive with non-ASCII digits`() {
        val a = node("٣")
        val b = node("1٤")
        val c = node("zєй")
        assertTrue(NameOrder.compare(a, b) < 0 && NameOrder.compare(b, c) < 0)
        assertTrue(NameOrder.compare(a, c) < 0, "порушено контракт Comparator — sortedWith може кинути IllegalArgumentException")
    }

    @Test
    fun `natural and Ukrainian order on typical file names`() {
        val sorted = listOf("10 трек.mp3", "2 трек.mp3", "Є.mp3", "Ґ.mp3", "г.mp3", "track02.mp3", "Track1.mp3", "ї.mp3", "і.mp3", "и.mp3").map { node(it) }.sortedWith(NameOrder).map { it.name }
        assertEquals(listOf("2 трек.mp3", "10 трек.mp3", "Track1.mp3", "track02.mp3", "г.mp3", "Ґ.mp3", "Є.mp3", "и.mp3", "і.mp3", "ї.mp3"), sorted)
    }

    @Test
    fun `queue - removing everything, the current one in shuffle and nothing at all`() {
        val tracks = (1..6).map { node("t$it.mp3") }
        val q = PlayQueue(tracks, start = 2, random = Random(3))
        q.setShuffle(true)
        assertEquals("t3.mp3", q.current?.name, "перемішування не перескакує поточний")
        val order = q.upcoming().map { it.name }
        val nextAfter = order[order.indexOf("t3.mp3") + 1]
        assertTrue(q.removeIf { it.name == "t3.mp3" })
        assertEquals(nextAfter, q.current?.name, "наступний за порядком програвання")
        assertFalse(q.removeIf { false })
        assertTrue(q.removeIf { true })
        assertNull(q.current)
        assertEquals(-1, q.position)
        assertNull(q.next())
        assertNull(q.previous())
        q.setShuffle(false)
        assertEquals(0, q.size)
    }

    @Test
    fun `queue - removing the last track while it plays leaves the queue at the end, not at the start`() {
        val q = PlayQueue((1..4).map { node("t$it.mp3") }, start = 3)
        assertTrue(q.removeIf { it.name == "t4.mp3" })
        assertEquals("t3.mp3", q.current?.name)
        assertFalse(q.hasNext())
        val e = PlayQueue(emptyList())
        assertNull(e.current)
        e.setShuffle(true)
        assertNull(e.next())
        assertEquals(e.current, e.jumpTo(5))
    }

    @Test
    fun `removal stops only what plays from that volume - a prefix of another mount is not the same volume`() {
        assertFalse(Removal.affects("/mnt/usb_storage/USB_DISK10/a.mp3", "/mnt/usb_storage/USB_DISK1", exists = { true }))
        assertTrue(Removal.affects("/mnt/usb_storage/USB_DISK1/a.mp3", "/mnt/usb_storage/USB_DISK1/", exists = { true }))
        assertTrue(Removal.affects("/storage/X/a.mp3", "/mnt/media_rw/X", exists = { false }), "псевдонім: файлу вже немає")
        assertFalse(Removal.affects("/storage/X/a.mp3", "/mnt/media_rw/Y", exists = { true }))
        assertFalse(Removal.affects(null, "/storage/X"))
        assertTrue(Removal.affects("content://com.android.externalstorage.documents/x", null))
    }

    @Test
    fun `proc mounts - junk lines, escaped spaces and internal storage are handled`() {
        val text = """
            garbage
            /dev/block/vold/8:1 /mnt/media_rw/My\040Stick vfat rw 0 0
            /dev/block/vold/8:2 /storage/emulated vfat rw 0 0
            /dev/fuse /storage/1234-ABCD fuse rw 0 0
            /dev/block/sda1 /data ext4 rw 0 0
            tmpfs /mnt/usb_storage tmpfs rw 0 0
            /dev/block/sdb1 /mnt/usb_storage/USB_DISK0/udisk0 vfat rw 0 0
        """.trimIndent()
        assertEquals(listOf("/mnt/media_rw/My Stick", "/storage/1234-ABCD", "/mnt/usb_storage/USB_DISK0/udisk0"), Volumes.fromProcMounts(text))
    }

    @Test
    @Disabled("BUG-33: два різні носії з однаковою останньою текою шляху зливаються в один")
    fun `BUG-33 two different sticks whose mount paths end with the same folder name are both listed`() {
        val v = Volumes.merge(
            listOf(
                "/mnt/usb_storage/USB_DISK0/udisk0" to Volumes.SOURCE_PROC_MOUNTS,
                "/mnt/usb_storage/USB_DISK1/udisk0" to Volumes.SOURCE_PROC_MOUNTS,
            ),
            canonical = { it },
            isMountedDir = { true },
            canRead = { true },
        )
        assertEquals(2, v.size, "$v")
    }
}
