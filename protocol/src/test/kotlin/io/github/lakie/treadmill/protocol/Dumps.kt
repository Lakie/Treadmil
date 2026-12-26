package io.github.lakie.treadmill.protocol

import java.io.File

/**
 * Читання дампів сніфера з docs/protocol/dumps (формати — tools/uart-sniffer/host/frames.py):
 * - `*.log`: рядки `HH:MM:SS.mmm <A|B> <сек> <n> | XX XX … |ascii|`; A — клавіатура → планшет,
 *   B — планшет → клавіатура. Решта рядків (мітки `#`, обрізані рядки) пропускається.
 * - `*.frames.txt`: вивід `frames.py` — `[час] ×N  XX XX* … [xor ok] [| розшифровка]`;
 *   кадр повторюється N разів, `*` — позначка зміненого байта. Лише канал A.
 */
object Dumps {
    enum class Channel { A, B }

    private val logLine = Regex("""^\S+ ([AB]) (\d+\.\d+) \d+ \| ([0-9A-F ]+?)\s+\|""")
    private val framesLine = Regex("""^\[\s*[\d.]+] ×(\d+)\s+(.*)$""")
    private val hexToken = Regex("""^([0-9A-F]{2})\*?$""")

    val dir: File by lazy {
        val path = System.getProperty("treadmill.dumpsDir")
            ?: error("системна властивість treadmill.dumpsDir не задана (див. protocol/build.gradle.kts)")
        File(path).also { check(it.isDirectory) { "немає теки дампів $it" } }
    }

    fun all(): List<File> = dir.listFiles { f -> f.name.endsWith(".log") || f.name.endsWith(".frames.txt") }
        .orEmpty().sortedBy { it.name }

    fun file(name: String): File = File(dir, name).also { check(it.isFile) { "немає дампу $name" } }

    /** Шматок потоку; [gapBefore] — перед ним на лінії була пауза понад [Protocol.FRAME_GAP_MS]. */
    class Chunk(val gapBefore: Boolean, val bytes: ByteArray)

    /**
     * Потік каналу шматками з ознакою паузи. У `*.log` час — момент першого байта рядка
     * (як у frames.py); у `*.frames.txt` кожен кадр ×N — окремий шматок після паузи.
     */
    fun chunks(file: File, channel: Channel): List<Chunk> {
        val out = ArrayList<Chunk>()
        var lastT: Double? = null
        file.useLines(Charsets.UTF_8) { lines ->
            for (line in lines) {
                if (file.name.endsWith(".log")) {
                    val m = logLine.find(line) ?: continue
                    if (m.groupValues[1] != channel.name) continue
                    val t = m.groupValues[2].toDouble()
                    val gap = lastT == null || t - lastT!! > Protocol.FRAME_GAP_MS / 1000.0
                    lastT = t
                    val bytes = m.groupValues[3].trim().split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }
                    out += Chunk(gap, bytes.toByteArray())
                } else {
                    if (channel != Channel.A) continue
                    val m = framesLine.find(line) ?: continue
                    val repeat = m.groupValues[1].toInt()
                    val body = m.groupValues[2].split("xor", "|").first()
                    val bytes = body.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map {
                        val t = hexToken.find(it) ?: error("${file.name}: незрозумілий токен '$it' у рядку: $line")
                        t.groupValues[1].toInt(16).toByte()
                    }.toByteArray()
                    repeat(repeat) { out += Chunk(true, bytes) }
                }
            }
        }
        return out
    }

    fun stream(file: File, channel: Channel): ByteArray =
        chunks(file, channel).fold(java.io.ByteArrayOutputStream()) { acc, c -> acc.apply { write(c.bytes) } }.toByteArray()

    /** Кадри стану з урахуванням пауз ([KeypadStatusParser.onGap]) — як читатиме сервіс. */
    fun keypadFramesWithGaps(file: File): Pair<List<KeypadStatus>, KeypadStatusParser> {
        val parser = KeypadStatusParser()
        val out = ArrayList<KeypadStatus>()
        for (c in chunks(file, Channel.A)) {
            if (c.gapBefore) parser.onGap()
            parser.feed(c.bytes, 0, c.bytes.size) { out += it }
        }
        return out to parser
    }

    fun keypadFrames(name: String): List<KeypadStatus> = KeypadStatusParser().feed(stream(file(name), Channel.A))

    fun commandFrames(name: String): List<CommandFrame> = CommandFrameParser().feed(stream(file(name), Channel.B))
}

fun hex(s: String): ByteArray = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
