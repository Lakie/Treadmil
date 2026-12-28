package io.github.lakie.treadmill.usbmedia

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbMediaTest {
    private val dir: File = Files.createTempDirectory("usb").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun track(name: String) = MediaNode("/usb/$name", name, false, MediaFilter.kindOf(name))

    @Test
    fun nameOrderIsAValidComparatorForMixedDigits() {
        val alphabet = "019٣٤۵-. aZєҐ"
        val rnd = java.util.Random(7)
        val names = (0 until 60).map { (1..rnd.nextInt(4) + 1).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("") }
        val nodes = names.map { MediaNode("/usb/$it", it, false, MediaKind.AUDIO) }
        for (a in nodes) for (b in nodes) {
            assertEquals(Integer.signum(NameOrder.compare(a, b)), -Integer.signum(NameOrder.compare(b, a)), "${a.name} / ${b.name}")
            for (c in nodes) {
                if (NameOrder.compare(a, b) < 0 && NameOrder.compare(b, c) < 0) assertTrue(NameOrder.compare(a, c) < 0, "${a.name} < ${b.name} < ${c.name}")
            }
        }
        assertEquals(listOf("2", "۳", "10"), listOf("10", "۳", "2").map { MediaNode(it, it, false, MediaKind.AUDIO) }.sortedWith(NameOrder).map { it.name })
    }

    @Test
    fun extensionFilter() {
        listOf("a.mp3", "B.MP3", "c.m4a", "d.aac", "e.flac", "f.ogg", "g.wav", "h.opus").forEach { assertEquals(MediaKind.AUDIO, MediaFilter.kindOf(it), it) }
        listOf("a.mp4", "b.MKV", "c.webm", "d.m4v").forEach { assertEquals(MediaKind.VIDEO, MediaFilter.kindOf(it), it) }
        listOf("a.txt", "b.jpg", "c", "mp3", "._a.mp3", ".hidden.mp4", "d.avi", "e.wma").forEach { assertNull(MediaFilter.kindOf(it), it) }
        assertFalse(MediaFilter.isBrowsableDir(".Trashes"))
        assertFalse(MediaFilter.isBrowsableDir("System Volume Information"))
        assertFalse(MediaFilter.isBrowsableDir("LOST.DIR"))
        assertTrue(MediaFilter.isBrowsableDir("Музика"))
    }

    @Test
    fun sortingDirsFirstNaturalAndUkrainian() {
        val nodes = listOf(
            track("10 трек.mp3"), track("2 трек.mp3"), track("b.mp3"), track("A.mp3"),
            MediaNode("/usb/Яблуко", "Яблуко", true), MediaNode("/usb/Ґанок", "Ґанок", true), MediaNode("/usb/Гора", "Гора", true),
            track("Їжак.mp3"), track("Іра.mp3"), track("Є.mp3"),
        )
        val sorted = nodes.sortedWith(NameOrder).map { it.name }
        assertEquals(listOf("Гора", "Ґанок", "Яблуко", "2 трек.mp3", "10 трек.mp3", "A.mp3", "b.mp3", "Є.mp3", "Іра.mp3", "Їжак.mp3"), sorted)
        assertTrue(NameOrder.compareNames("track 002", "track 10") < 0)
    }

    @Test
    fun fileListerShowsOnlyDirsAndMediaSorted() {
        File(dir, "Album").mkdir()
        File(dir, ".hidden").mkdir()
        File(dir, "LOST.DIR").mkdir()
        listOf("2.mp3", "10.mp3", "1.mp3", "clip.mp4", "notes.txt", "cover.jpg", "._1.mp3").forEach { File(dir, it).writeText("x") }
        val nodes = FileLister.list(dir)
        assertEquals(listOf("Album", "1.mp3", "2.mp3", "10.mp3", "clip.mp4"), nodes.map { it.name })
        assertEquals(listOf("1.mp3", "2.mp3", "10.mp3"), FileLister.tracks(nodes).map { it.name })
        assertEquals(emptyList(), FileLister.list(File(dir, "немає")))
    }

    @Test
    fun queueNextPreviousAndEnd() {
        val q = PlayQueue(listOf(track("1.mp3"), track("2.mp3"), track("3.mp3")), start = 1)
        assertEquals("2.mp3", q.current?.name)
        assertEquals("3.mp3", q.next()?.name)
        assertNull(q.next(), "кінець черги — без повтору")
        assertEquals("3.mp3", q.current?.name)
        assertEquals("2.mp3", q.previous()?.name)
        assertEquals("1.mp3", q.previous()?.name)
        assertEquals("1.mp3", q.previous()?.name)
        assertEquals("3.mp3", q.jumpTo(2)?.name)
        assertNull(PlayQueue(emptyList()).current)
    }

    @Test
    fun shuffleKeepsCurrentAndContainsAll() {
        val tracks = (1..20).map { track("$it.mp3") }
        val q = PlayQueue(tracks, start = 5, random = Random(42))
        q.setShuffle(true)
        assertTrue(q.shuffled)
        assertEquals("6.mp3", q.current?.name)
        assertEquals(0, q.position)
        assertEquals(tracks.toSet(), q.upcoming().toSet())
        assertTrue(q.upcoming() != tracks, "порядок змінився")
        val second = q.next()
        q.setShuffle(false)
        assertEquals(second, q.current, "вимкнення перемішування не перескакує")
        assertEquals(tracks, q.upcoming())
    }

    @Test
    fun removalDropsTracksFromRemovedVolume() {
        val a = MediaNode("/storage/AAAA/1.mp3", "1.mp3", false, MediaKind.AUDIO)
        val b = MediaNode("/storage/BBBB/2.mp3", "2.mp3", false, MediaKind.AUDIO)
        val c = MediaNode("/storage/AAAA/3.mp3", "3.mp3", false, MediaKind.AUDIO)
        val q = PlayQueue(listOf(a, b, c), start = 0)
        assertTrue(q.removeIf { Removal.affects(it.id, "/storage/AAAA") { true } }, "поточний зник")
        assertEquals(listOf(b), q.tracks)
        assertEquals(b, q.current)
        val q2 = PlayQueue(listOf(a, b, c), start = 1)
        assertFalse(q2.removeIf { Removal.affects(it.id, "/storage/AAAA") { true } })
        assertEquals(b, q2.current)
        assertTrue(PlayQueue(listOf(a)).apply { removeIf { true } }.current == null)
    }

    @Test
    fun removalAffectsOnlyWhatIsPlaying() {
        assertTrue(Removal.affects("/mnt/usb_storage/USB_DISK0/a.mp4", "/mnt/usb_storage/USB_DISK0/") { true })
        assertFalse(Removal.affects("/mnt/usb_storage/USB_DISK1/a.mp4", "/mnt/usb_storage/USB_DISK0") { true })
        assertFalse(Removal.affects("/mnt/usb_storage/USB_DISK00/a.mp4", "/mnt/usb_storage/USB_DISK0") { true })
        // Псевдонім /mnt/media_rw ↔ /storage: шлях інший, але файлу вже немає.
        assertTrue(Removal.affects("/storage/AAAA/a.mp3", "/mnt/media_rw/AAAA") { false })
        assertFalse(Removal.affects(null, "/storage/AAAA") { false })
        assertTrue(Removal.affects("content://com.android.externalstorage.documents/tree/x", null))
    }

    @Test
    fun procMountsFindsRemovableVolumes() {
        val mounts = """
            rootfs / rootfs ro,seclabel 0 0
            /dev/block/platform/ff0f0000.rksdmmc/by-name/system /system ext4 ro 0 0
            /dev/fuse /storage/emulated fuse rw 0 0
            /dev/block/vold/public:8,1 /mnt/media_rw/1A2B-3C4D vfat rw 0 0
            /dev/fuse /storage/1A2B-3C4D fuse rw 0 0
            /dev/block/sda1 /mnt/usb_storage/USB_DISK0/udisk0 vfat rw 0 0
            /dev/block/vold/public:179,65 /mnt/media_rw/My\040Disk exfat rw 0 0
            tmpfs /mnt tmpfs rw 0 0
        """.trimIndent()
        assertEquals(
            listOf("/mnt/media_rw/1A2B-3C4D", "/storage/1A2B-3C4D", "/mnt/usb_storage/USB_DISK0/udisk0", "/mnt/media_rw/My Disk"),
            Volumes.fromProcMounts(mounts),
        )
    }

    @Test
    fun mergePrefersReadablePathAndDropsDuplicates() {
        val cands = listOf(
            "/mnt/media_rw/1A2B-3C4D" to Volumes.SOURCE_PROC_MOUNTS,
            "/storage/1A2B-3C4D" to Volumes.SOURCE_STORAGE_MANAGER,
            "/storage/1A2B-3C4D" to Volumes.SOURCE_APP_DIRS,
            "/storage/emulated/0" to Volumes.SOURCE_APP_DIRS,
            "/mnt/usb_storage/USB_DISK0" to Volumes.SOURCE_KNOWN_PATH,
            "/mnt/usb_storage/USB_DISK1" to Volumes.SOURCE_KNOWN_PATH,
        )
        val v = Volumes.merge(
            cands,
            canonical = { it },
            isMountedDir = { it != "/mnt/usb_storage/USB_DISK1" },
            canRead = { !it.startsWith("/mnt/media_rw") },
        )
        assertEquals(listOf("/storage/1A2B-3C4D", "/mnt/usb_storage/USB_DISK0"), v.map { it.path })
        assertTrue(v.all { it.readable })
        assertEquals("немає", Volumes.describe(emptyList()))
        assertEquals("/mnt/media_rw/X (без доступу)", Volumes.describe(listOf(Volume("/mnt/media_rw/X", "X", "", false))))
        assertEquals("/storage/1A2B-3C4D", Volumes.rootOfAppDir("/storage/1A2B-3C4D/Android/data/io.github.lakie.treadmill/files"))
        assertNull(Volumes.rootOfAppDir("/data/data/x"))
        assertEquals(
            listOf("/mnt/usb_storage/USB_DISK0" to Volumes.SOURCE_KNOWN_PATH, "/storage/ABCD" to Volumes.SOURCE_KNOWN_PATH),
            Volumes.knownCandidates { root ->
                when (root) {
                    "/mnt/usb_storage" -> listOf("USB_DISK0")
                    "/storage" -> listOf("emulated", "self", "ABCD")
                    else -> null
                }
            },
        )
    }

    @Test
    fun errorMessagesInsteadOfCrash() {
        assertTrue("не підтримується" in PlaybackError.message(1, PlaybackError.MEDIA_ERROR_UNSUPPORTED, "a.mkv"))
        assertTrue("пошкоджений" in PlaybackError.message(1, PlaybackError.MEDIA_ERROR_MALFORMED, "a.mp4"))
        assertTrue("Флешку вийняли" in PlaybackError.message(1, PlaybackError.MEDIA_ERROR_IO, "a.mp3"))
        assertTrue("кодек" in PlaybackError.message(1, -2147483648, "a.mkv"))
    }

    /**
     * Сторож: плеєр не має жодного доступу до доріжки. У `:usb-media` і в `app/.../usb/` немає
     * ITreadmill, ConsoleRuntime, контролера, команд, `stop(` (плеєр — `pausePlayback`/`release`).
     */
    @Test
    fun playerHasNoAccessToTreadmill() {
        val roots = listOf(File("src/main/kotlin"), File("../app/src/main/kotlin/io/github/lakie/treadmill/app/usb"))
        assertTrue(roots[0].isDirectory)
        assertTrue(roots[1].isDirectory, "немає ${roots[1].absolutePath}")
        val forbidden = Regex(
            """ITreadmill|TreadmillApi|ConsoleRuntime|ConsoleController|TreadmillPort|HumanTap|treadmill\.(link|control|api|protocol|serial)\b|""" +
                """\b`?stop`?\s*\(|::\s*`?stop\b|\b(setSpeed|setIncline|speedStep|inclineStep|speedPreset|inclinePreset|inclineZero|emulatorKey|resumeProgram|startProgram)\s*\(|\brt\.|\bcontroller\b""",
        )
        val bad = roots.flatMap { r ->
            r.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
                f.readLines().mapIndexedNotNull { i, l -> if (!l.trimStart().startsWith("*") && forbidden.containsMatchIn(l.substringBefore("//"))) "${f.name}:${i + 1}: ${l.trim()}" else null }
            }
        }
        assertEquals(emptyList(), bad)
    }
}
