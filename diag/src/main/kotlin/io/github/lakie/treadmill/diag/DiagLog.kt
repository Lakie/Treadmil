package io.github.lakie.treadmill.diag

import io.github.lakie.treadmill.export.ClockSanity
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Діагностичний журнал одного процесу: `<dir>/<name>.log` і попередній `<dir>/<name>.1.log`,
 * кожен до [maxBytes] (за замовчуванням 2 × 5 МБ). Рядок: локальний час з мс, процес, тег, текст.
 * Поки годинник без часу з мережі (R804 без батарейки RTC — 2011 рік, docs/dev/clock.md), після
 * часу стоїть `[час? +<с>]` — монотонний час від завантаження, за яким рядки можна впорядкувати.
 *
 * [log] не блокує: рядок кладеться в обмежену чергу, файл пише окремий потік. Черга повна —
 * рядок відкидається (лічильник [dropped]; про пропуск з'явиться запис). Так журнал не гальмує
 * головний потік і цикл 200 мс у `:link`. Кожен рядок проходить [Redact].
 */
public class DiagLog(
    public val dir: File,
    public val name: String,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
    capacity: Int = DEFAULT_CAPACITY,
    /** Монотонний час, мс (не стрибає, коли годинник синхронізується). */
    private val monotonic: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val queue = ArrayBlockingQueue<String>(capacity)
    private val droppedCount = AtomicLong()
    private val pending = AtomicLong()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private val thread = Thread(::loop, "diag-$name").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    }

    @Volatile
    private var closed = false

    init {
        dir.mkdirs()
        thread.start()
    }

    public val current: File get() = File(dir, "$name.log")
    public val previous: File get() = File(dir, "$name.1.log")
    public val dropped: Long get() = droppedCount.get()

    /** Файли журналу від старішого до новішого (лише наявні). */
    public fun files(): List<File> = listOf(previous, current).filter { it.isFile }

    public fun log(tag: String, message: String) {
        if (closed) return
        val line = "${clock()}\t${monotonic()}\t$tag\t$message"
        pending.incrementAndGet()
        if (!queue.offer(line)) {
            pending.decrementAndGet()
            droppedCount.incrementAndGet()
        }
    }

    /** Дочекатися запису всього, що в черзі (для zip у цьому ж процесі). @return true — встигли. */
    public fun flush(timeoutMs: Long = 2_000): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (pending.get() > 0) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    public fun close() {
        closed = true
        thread.interrupt()
    }

    private fun loop() {
        var out: OutputStream? = null
        var size = current.length()
        var reportedDrops = 0L
        val batch = ArrayList<String>(256)
        try {
            while (!closed) {
                val first = queue.poll(1, TimeUnit.SECONDS) ?: continue
                batch.clear()
                batch += first
                queue.drainTo(batch, 255)
                val taken = batch.size
                try {
                    val drops = droppedCount.get()
                    if (drops != reportedDrops) {
                        batch.add(0, "${clock()}\t${monotonic()}\tdiag\tпропущено ${drops - reportedDrops} записів (черга повна)")
                        reportedDrops = drops
                    }
                    for (raw in batch) {
                        val data = (format(raw) + "\n").toByteArray(Charsets.UTF_8)
                        val bytes = data.size.toLong()
                        if (out == null || size + bytes > maxBytes) {
                            out?.close()
                            if (size + bytes > maxBytes && current.isFile) rotate()
                            out = BufferedOutputStream(FileOutputStream(current, true))
                            size = current.length()
                        }
                        out.write(data)
                        size += bytes
                    }
                    out?.flush()
                } catch (_: IOException) {
                    // Флеш заповнений чи файл зник — журнал не важливіший за консоль.
                    runCatching { out?.close() }
                    out = null
                    size = current.length()
                }
                pending.addAndGet(-taken.toLong())
            }
        } catch (_: InterruptedException) {
            // close()
        } finally {
            runCatching { out?.close() }
        }
    }

    private fun rotate() {
        previous.delete()
        current.renameTo(previous)
    }

    private fun format(raw: String): String {
        val a = raw.indexOf('\t')
        val m = raw.indexOf('\t', a + 1)
        val b = raw.indexOf('\t', m + 1)
        if (a < 0 || m < 0 || b < 0) return Redact.line(raw)
        val t = raw.substring(0, a).toLongOrNull() ?: 0
        val unsynced = if (ClockSanity.isValid(t)) "" else " [час? +${monoLabel(raw.substring(a + 1, m).toLongOrNull() ?: 0)}]"
        return "${stamp.format(Date(t))}$unsynced [$name] ${raw.substring(m + 1, b)}: ${Redact.line(raw.substring(b + 1))}"
    }

    private fun monoLabel(ms: Long): String = "${ms / 1000}.${(ms % 1000).toString().padStart(3, '0')}"

    public companion object {
        public const val DEFAULT_MAX_BYTES: Long = 5L * 1024 * 1024
        public const val DEFAULT_CAPACITY: Int = 4096
    }
}

/**
 * Журнал процесу для викликів звідусіль: до [install] — нічого не робить. Теги — коротко, що це:
 * `tx`, `rx`, `cmd`, `ui`, `profile`, `port`, `ota`, `app`.
 */
public object Diag {
    @Volatile
    private var instance: DiagLog? = null

    public val log: DiagLog? get() = instance

    @Synchronized
    public fun install(dir: File, process: String): DiagLog = instance ?: DiagLog(dir, process).also { instance = it }

    public fun log(tag: String, message: String) {
        instance?.log(tag, message)
    }
}
