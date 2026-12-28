package io.github.lakie.treadmill.usbmedia

import java.io.File
import java.util.Locale

public enum class MediaKind { AUDIO, VIDEO }

/**
 * Фільтр за розширенням. Список — те, що Android 6 відтворює штатно (Stagefright і апаратні
 * декодери RK3368 через OMX): чи справді піде конкретний файл (кодек усередині mkv/mp4), скаже
 * лише плеєр — тоді зрозуміле повідомлення ([PlaybackError]).
 */
public object MediaFilter {
    public val AUDIO: Set<String> = setOf("mp3", "m4a", "aac", "flac", "ogg", "oga", "opus", "wav")
    public val VIDEO: Set<String> = setOf("mp4", "m4v", "mkv", "webm")

    public fun kindOf(name: String): MediaKind? {
        if (name.startsWith(".")) return null // службові файли macOS (._track.mp3) і приховані
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            in AUDIO -> MediaKind.AUDIO
            in VIDEO -> MediaKind.VIDEO
            else -> null
        }
    }

    /** Теки, які не показуємо: приховані й системні теки носія. */
    public fun isBrowsableDir(name: String): Boolean =
        !name.startsWith(".") && name !in SYSTEM_DIRS && !name.equals("System Volume Information", ignoreCase = true)

    private val SYSTEM_DIRS = setOf("LOST.DIR", "\$RECYCLE.BIN", "RECYCLER", "Android")
}

/**
 * Елемент броузера: тека або медіафайл. [id] — шлях до файлу або content-URI (системний вибір
 * тек), плеєр розуміє обидва.
 */
public data class MediaNode(val id: String, val name: String, val isDir: Boolean, val kind: MediaKind? = null)

/**
 * Сортування за назвою: теки першими, далі файли; без регістру, за абеткою мови (українська
 * «є», «і», «ї» на своїх місцях), числа — як числа («2 трек» перед «10 трек»).
 */
public object NameOrder : Comparator<MediaNode> {
    // Власний порядок, а не Collator: у JDK і на Android 6 правила для «ґ» різні.
    private const val UK = "абвгґдеєжзиіїйклмнопрстуфхцчшщьюя"

    override fun compare(a: MediaNode, b: MediaNode): Int {
        if (a.isDir != b.isDir) return if (a.isDir) -1 else 1
        val c = compareNames(a.name, b.name)
        return if (c != 0) c else a.name.compareTo(b.name)
    }

    public fun compareNames(a: String, b: String): Int {
        val ca = chunks(a)
        val cb = chunks(b)
        for (i in 0 until minOf(ca.size, cb.size)) {
            val x = ca[i]
            val y = cb[i]
            val xd = isNumDigit(x[0])
            val yd = isNumDigit(y[0])
            val r = when {
                xd && yd -> compareNumbers(x, y)
                else -> compareText(x, y)
            }
            if (r != 0) return r
        }
        return ca.size.compareTo(cb.size)
    }

    private fun compareText(x: String, y: String): Int {
        for (i in 0 until minOf(x.length, y.length)) {
            val r = key(x[i]).compareTo(key(y[i]))
            if (r != 0) return r
        }
        return x.length.compareTo(y.length)
    }

    /** Латиниця й знаки — за кодом без регістру, далі кирилиця за українською абеткою. */
    private fun key(c: Char): Int {
        if (c.isDigit()) return norm(c).code
        val l = c.lowercaseChar()
        val i = UK.indexOf(l)
        return when {
            i >= 0 -> 0x10000 + i * 4
            l == 'ё' -> 0x10000 + UK.indexOf('е') * 4 + 1
            l == 'ы' -> 0x10000 + UK.indexOf('и') * 4 + 1
            l == 'э' -> 0x10000 + UK.indexOf('є') * 4 + 1
            l == 'ъ' -> 0x10000 + UK.indexOf('ь') * 4 + 1
            l in '\u0400'..'\u04FF' -> 0x20000 + l.code
            else -> l.code
        }
    }

    private fun compareNumbers(x: String, y: String): Int {
        val a = x.map(::norm).joinToString("").trimStart('0')
        val b = y.map(::norm).joinToString("").trimStart('0')
        if (a.length != b.length) return a.length.compareTo(b.length)
        val c = a.compareTo(b)
        return if (c != 0) c else x.length.compareTo(y.length)
    }

    /**
     * Цифра будь-якої писемності (`Char.isDigit`), але **значення** завжди нормалізується до ASCII
     * `0-9` ([norm]) — і в числах, і в ключі символу. Раніше числа з не-ASCII цифр порівнювались
     * за кодом символу, і контракт Comparator порушувався («٣» < «1٤» < «z», але «٣» > «z»).
     */
    private fun isNumDigit(c: Char): Boolean = c.isDigit()

    private fun norm(c: Char): Char = if (c in '0'..'9') c else Character.digit(c, 10).let { if (it in 0..9) '0' + it else c }

    private fun chunks(s: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < s.length) {
            val digit = isNumDigit(s[i])
            var j = i
            while (j < s.length && isNumDigit(s[j]) == digit) j++
            out += s.substring(i, j)
            i = j
        }
        return out
    }
}

/** Вміст теки на диску: лише теки й медіафайли, відсортовані. Викликати не з головного потоку. */
public object FileLister {
    public const val MAX_ENTRIES: Int = 5_000

    public fun list(dir: File, kindOf: (String) -> MediaKind? = MediaFilter::kindOf): List<MediaNode> {
        val files = dir.listFiles() ?: return emptyList()
        val out = ArrayList<MediaNode>()
        for (f in files) {
            val node = if (f.isDirectory) {
                if (MediaFilter.isBrowsableDir(f.name)) MediaNode(f.path, f.name, true) else null
            } else {
                kindOf(f.name)?.let { MediaNode(f.path, f.name, false, it) }
            }
            if (node != null) out += node
        }
        // Спершу сортування, потім межа: інакше показувалися б випадкові 5000, а не перші за назвою.
        return out.sortedWith(NameOrder).take(MAX_ENTRIES)
    }

    /** «Відтворити теку»: аудіофайли цієї теки за назвою (без вкладених). */
    public fun tracks(nodes: List<MediaNode>): List<MediaNode> = nodes.filter { !it.isDir && it.kind == MediaKind.AUDIO }
}
