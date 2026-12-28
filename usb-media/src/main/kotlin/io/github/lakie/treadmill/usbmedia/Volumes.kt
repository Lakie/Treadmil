package io.github.lakie.treadmill.usbmedia

import java.io.File

/** Змонтований носій. [source] — звідки дізналися (для діагностики). */
public data class Volume(val path: String, val label: String, val source: String, val readable: Boolean)

/**
 * Пошук носіїв без одного зашитого шляху (docs/dev/usb-media.md). Кандидати збирає Android-шар:
 * `StorageManager`, `getExternalFilesDirs`, `/proc/mounts`, відомі шляхи Rockchip. Тут —
 * розбір і злиття, щоб це перевірялося на JVM.
 */
public object Volumes {
    /** Відомі шляхи USB на Rockchip / AOSP Android 6 (самі теки або їхні підтеки — носії). */
    public val KNOWN_ROOTS: List<String> = listOf(
        "/mnt/usb_storage",
        "/mnt/usbhost",
        "/mnt/usbhost1",
        "/mnt/udisk",
        "/mnt/media_rw",
        "/storage",
        "/mnt/external_sd",
        "/mnt/sdcard/external_usb",
    )

    /** Теки в /storage, що не є знімними носіями. */
    private val NOT_REMOVABLE = setOf("emulated", "self", "sdcard0", "sdcard", "legacy")

    private val FS_TYPES = setOf("vfat", "exfat", "texfat", "ntfs", "tntfs", "ufsd", "fuseblk", "sdfat", "msdos", "fuse", "sdcardfs", "ext4", "ext3", "ext2", "f2fs", "hfsplus")

    /**
     * Точки монтування знімних носіїв із тексту `/proc/mounts`: пристрої `/dev/block/vold/…`,
     * `/dev/block/sd*` або fuse/sdcardfs поверх `/mnt/media_rw`, у теках, схожих на USB чи SD.
     */
    public fun fromProcMounts(text: String): List<String> = text.lineSequence().mapNotNull { line ->
        val p = line.trim().split(Regex("\\s+"))
        if (p.size < 3) return@mapNotNull null
        val device = p[0]
        val mount = p[1].replace("\\040", " ")
        val fs = p[2]
        if (fs !in FS_TYPES) return@mapNotNull null
        if (!looksRemovableMount(mount)) return@mapNotNull null
        val blockDevice = device.startsWith("/dev/block/vold/") || device.startsWith("/dev/block/sd") || device.startsWith("/dev/sd")
        val overlay = fs == "fuse" || fs == "sdcardfs" || device.startsWith("/mnt/media_rw/")
        if (blockDevice || overlay) mount else null
    }.distinct().toList()

    public fun looksRemovableMount(path: String): Boolean {
        if (path.startsWith("/mnt/usb_storage/") || path.startsWith("/mnt/usbhost") || path.startsWith("/mnt/udisk") ||
            path.startsWith("/mnt/media_rw/") || path.startsWith("/mnt/external_sd") || path.startsWith("/mnt/sdcard/external_usb")
        ) {
            return true
        }
        if (path.startsWith("/storage/")) {
            val first = path.removePrefix("/storage/").substringBefore('/')
            return first.isNotEmpty() && first !in NOT_REMOVABLE
        }
        return false
    }

    /**
     * Корінь носія з теки застосунку `getExternalFilesDirs`: `/storage/1234-ABCD/Android/data/pkg/files`
     * → `/storage/1234-ABCD`.
     */
    public fun rootOfAppDir(path: String): String? {
        val i = path.indexOf("/Android/data/")
        if (i <= 0) return null
        return path.substring(0, i)
    }

    /**
     * Злиття кандидатів: без дублікатів (за канонічним шляхом), лише справді змонтовані й не
     * вбудована пам'ять. [canonical] і [isMountedDir] — від Android-шару (у тестах — підміна).
     */
    public fun merge(
        candidates: List<Pair<String, String>>,
        canonical: (String) -> String = { runCatching { File(it).canonicalPath }.getOrDefault(it) },
        isMountedDir: (String) -> Boolean = { File(it).isDirectory },
        canRead: (String) -> Boolean = { File(it).list() != null },
        label: (String) -> String = { it.substringAfterLast('/') },
    ): List<Volume> {
        val seen = LinkedHashMap<String, Volume>()
        for ((path, source) in candidates) {
            if (!looksRemovableMount(path) && source != SOURCE_STORAGE_MANAGER) continue
            if (!isMountedDir(path)) continue
            val key = canonical(path)
            val existing = seen[key]
            if (existing != null) {
                // Шлях, який застосунок може прочитати, кращий за /mnt/media_rw (лише для root).
                if (!existing.readable && canRead(path)) seen[key] = existing.copy(path = path, readable = true)
                continue
            }
            seen[key] = Volume(path, label(path), source, canRead(path))
        }
        // Той самий носій у /mnt/media_rw/X і /storage/X (X — UUID чи мітка тому) — лишити один
        // (той, що читається). Решту групуємо за повним шляхом: USB_DISK0/udisk0 і
        // USB_DISK1/udisk0 — різні флешки.
        val byVolume = seen.values.groupBy { volumeKey(it.path) }
        return byVolume.values.map { group -> group.firstOrNull { it.readable } ?: group.first() }
    }

    private fun volumeKey(path: String): String {
        val p = path.trimEnd('/')
        for (root in listOf("/mnt/media_rw/", "/storage/")) {
            if (p.startsWith(root) && '/' !in p.removePrefix(root)) return "volume:" + p.removePrefix(root)
        }
        return p
    }

    /** Підтеки відомих коренів (наприклад, `/mnt/usb_storage/USB_DISK0`) як кандидати. */
    public fun knownCandidates(list: (String) -> List<String>?): List<Pair<String, String>> = KNOWN_ROOTS.flatMap { root ->
        list(root).orEmpty().map { "$root/$it" }.filter { looksRemovableMount(it) }.map { it to SOURCE_KNOWN_PATH }
    }

    /** Рядок для «Носії: …» у діагностиці. */
    public fun describe(volumes: List<Volume>): String =
        if (volumes.isEmpty()) "немає" else volumes.joinToString("; ") { v -> v.path + (if (v.readable) "" else " (без доступу)") }

    public const val SOURCE_STORAGE_MANAGER: String = "StorageManager"
    public const val SOURCE_APP_DIRS: String = "getExternalFilesDirs"
    public const val SOURCE_PROC_MOUNTS: String = "/proc/mounts"
    public const val SOURCE_KNOWN_PATH: String = "відомий шлях"
}

/**
 * Що робити, коли носій зник (ACTION_MEDIA_UNMOUNTED / REMOVED / EJECT чи помилка читання):
 * якщо те, що грає, лежало на ньому, — зупинити плеєр. І більше нічого.
 */
public object Removal {
    /** [playingId] — шлях або content-URI; [mountPath] — шлях носія з інтенту (може бути null). */
    public fun affects(playingId: String?, mountPath: String?, exists: (String) -> Boolean = { File(it).exists() }): Boolean {
        if (playingId == null) return false
        // URI документа (системний вибір тек): носій за ним не визначити — будь-яке зникнення носія зупиняє.
        if (playingId.startsWith("content://")) return true
        if (mountPath != null) {
            val m = mountPath.trimEnd('/')
            if (playingId == m || playingId.startsWith("$m/")) return true
        }
        // Шлях носія невідомий або інший псевдонім (/mnt/media_rw ↔ /storage): чи файл ще є.
        return !exists(playingId)
    }
}

/** Повідомлення людині замість падіння: коди `MediaPlayer.OnErrorListener`. */
public object PlaybackError {
    public const val MEDIA_ERROR_UNKNOWN: Int = 1
    public const val MEDIA_ERROR_SERVER_DIED: Int = 100
    public const val MEDIA_ERROR_IO: Int = -1004
    public const val MEDIA_ERROR_MALFORMED: Int = -1007
    public const val MEDIA_ERROR_UNSUPPORTED: Int = -1010
    public const val MEDIA_ERROR_TIMED_OUT: Int = -110

    public fun message(what: Int, extra: Int, name: String): String = when {
        extra == MEDIA_ERROR_UNSUPPORTED || what == MEDIA_ERROR_UNSUPPORTED ->
            "«$name»: формат або кодек не підтримується цим планшетом. Спробуйте MP4 (H.264, AAC) або MP3."
        extra == MEDIA_ERROR_MALFORMED || what == MEDIA_ERROR_MALFORMED -> "«$name»: файл пошкоджений або недописаний."
        extra == MEDIA_ERROR_IO || what == MEDIA_ERROR_IO -> "«$name»: не вдалося прочитати файл. Флешку вийняли?"
        extra == MEDIA_ERROR_TIMED_OUT -> "«$name»: носій не відповідає."
        what == MEDIA_ERROR_SERVER_DIED -> "Медіасервіс Android перезапустився. Увімкніть файл ще раз."
        // Невідома помилка декодера на Android 6 — найчастіше кодек, якого немає (H.265 10-bit, AC3, DTS).
        else -> "«$name» не відтворюється (код $what/$extra). Можливо, кодек не підтримується: спробуйте MP4 (H.264, AAC)."
    }
}
