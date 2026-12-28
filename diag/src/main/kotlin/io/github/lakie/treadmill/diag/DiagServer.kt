package io.github.lakie.treadmill.diag

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Semaphore

/** Збережені налаштування (у :app — приватні prefs). */
public interface KeyValueStore {
    public fun get(key: String): String?
    public fun put(key: String, value: String?)
}

/**
 * Стан «Логи по мережі»: перемикач і PIN зберігаються, тож переживають рестарт процесу й
 * перезавантаження. Автоматично не вимикається (рішення замовника): лише перемикачем.
 */
public class DiagServerSettings(private val store: KeyValueStore, private val random: SecureRandom = SecureRandom()) {
    public var enabled: Boolean
        get() = store.get(KEY_ENABLED) == "1"
        set(value) {
            if (value && store.get(KEY_PIN) == null) newPin()
            store.put(KEY_ENABLED, if (value) "1" else null)
        }

    /** Постійний PIN (6 цифр); створюється при першому ввімкненні. */
    public val pin: String get() = store.get(KEY_PIN) ?: newPin()

    /** «Новий PIN»: старий одразу перестає працювати. */
    public fun newPin(): String {
        val p = "%06d".format(random.nextInt(1_000_000))
        store.put(KEY_PIN, p)
        return p
    }

    private companion object {
        const val KEY_ENABLED = "diag.net.enabled"
        const val KEY_PIN = "diag.net.pin"
    }
}

/**
 * Обмеження спроб PIN **для кожної адреси окремо**: чужий у мережі не блокує власника.
 * [maxFailures] невдалих поспіль — адреса заблокована на [baseLockMs], кожна наступна серія
 * подвоює блокування (до [maxLockMs]). Вдалий PIN скидає лічильник адреси. Порівняння — за сталий час.
 *
 * - Лічильники ще не заблокованих адрес — не більше [maxTracked] (найстаріші витісняються).
 *   **Блокування не витісняються**: вони в окремому переліку й зникають лише через [maxLockMs]
 *   після закінчення (тоді й серія скидається).
 * - Загальна межа сервера: понад [globalMaxFailures] невдалих спроб з усіх адрес за ковзну
 *   хвилину — загальне блокування з тим самим наростанням (проти перебору з багатьох адрес IPv6).
 */
public class PinGate(
    private val clock: () -> Long,
    private val maxFailures: Int = 5,
    private val baseLockMs: Long = 60_000,
    private val maxLockMs: Long = 3_600_000,
    private val maxTracked: Int = 256,
    private val globalMaxFailures: Int = 20,
) {
    private class Entry(var failures: Int = 0, var series: Int = 0, var lockedUntil: Long = 0)

    private val counting = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxTracked
    }
    private val locked = HashMap<String, Entry>()
    private val recentFailures = ArrayDeque<Long>()
    private var globalSeries = 0
    private var globalUntil = 0L

    public enum class Verdict { OK, WRONG, LOCKED }

    @Synchronized
    public fun check(address: String, given: String?, expected: String): Verdict {
        val now = clock()
        locked.values.removeAll { now - it.lockedUntil > maxLockMs }
        if (globalSeries > 0 && now - globalUntil > maxLockMs) globalSeries = 0
        if (now < globalUntil) return Verdict.LOCKED
        val e = locked[address] ?: counting.getOrPut(address) { Entry() }
        if (now < e.lockedUntil) return Verdict.LOCKED
        val ok = given != null && MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())
        if (ok) {
            locked.remove(address)
            counting.remove(address)
            return Verdict.OK
        }
        failedGlobally(now)
        if (++e.failures >= maxFailures) {
            e.failures = 0
            e.series++
            e.lockedUntil = now + lockFor(e.series)
            counting.remove(address)
            locked[address] = e
        }
        return Verdict.WRONG
    }

    /** Скільки ще заблоковано адресу (з урахуванням загального блокування), мс; 0 — ні. */
    @Synchronized
    public fun lockedForMs(address: String): Long {
        val until = maxOf(locked[address]?.lockedUntil ?: counting[address]?.lockedUntil ?: 0, globalUntil)
        return (until - clock()).coerceAtLeast(0)
    }

    private fun failedGlobally(now: Long) {
        while (recentFailures.isNotEmpty() && now - recentFailures.first() >= 60_000) recentFailures.removeFirst()
        recentFailures.addLast(now)
        if (recentFailures.size >= globalMaxFailures) {
            recentFailures.clear()
            globalSeries++
            globalUntil = now + lockFor(globalSeries)
        }
    }

    private fun lockFor(series: Int): Long = (baseLockMs shl (series - 1).coerceAtMost(20)).coerceAtMost(maxLockMs)
}

/**
 * HTTP-сервер журналу **лише для читання** (docs/dev/debug-logs.md). Відповідає лише адресам
 * локальної мережі (приватні, link-local, loopback); кожен запит, крім `/`, — з `?pin=`.
 *
 * - `GET /logs?pin=…` — zip журналів обох процесів (+ [extras]);
 * - `GET /tail?pin=…` — останні рядки й далі наживо (chunked), доки клієнт не від'єднається.
 *
 * Жодних команд доріжці: сервер лише читає файли з [logDir].
 */
public class DiagServer(
    private val port: Int,
    private val logDir: File,
    private val pin: () -> String,
    private val extras: Map<String, () -> String> = emptyMap(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { Diag.log("net", it) },
    private val bindAddress: InetAddress? = null,
) {
    private val gate = PinGate(clock)
    private val slots = Semaphore(MAX_CLIENTS)

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var tailClient: Socket? = null

    public val isRunning: Boolean get() = server?.isClosed == false

    /** Фактичний порт (для тестів з портом 0). */
    public val boundPort: Int get() = server?.localPort ?: -1

    @Synchronized
    public fun start() {
        if (isRunning) return
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(bindAddress, port))
        server = s
        log("сервер журналу слухає порт ${s.localPort}")
        Thread({ acceptLoop(s) }, "diag-http").apply { isDaemon = true }.start()
    }

    @Synchronized
    public fun close() {
        val s = server ?: return
        server = null
        runCatching { s.close() }
        log("сервер журналу зупинено")
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try {
                s.accept()
            } catch (_: IOException) {
                break
            }
            if (!slots.tryAcquire()) {
                runCatching { c.close() }
                continue
            }
            Thread({
                try {
                    c.use { handle(it) }
                } catch (_: IOException) {
                    // клієнт пішов
                } catch (_: RuntimeException) {
                    // один поганий запит не валить сервер
                } finally {
                    slots.release()
                }
            }, "diag-http-client").apply { isDaemon = true }.start()
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = READ_TIMEOUT_MS
        // soTimeout діє лише на читання: клієнт, що не читає, міг би вічно тримати запис (і слот).
        val out = StallGuard(c.getOutputStream(), c)
        val watch = watchdog.scheduleWithFixedDelay({ out.checkStall() }, 1, 1, java.util.concurrent.TimeUnit.SECONDS)
        try {
            serve(c, out)
        } finally {
            watch.cancel(false)
        }
    }

    /** Запис, що висить довше за [WRITE_STALL_MS], закриває з'єднання. */
    private inner class StallGuard(private val out: OutputStream, private val socket: Socket) : OutputStream() {
        @Volatile
        private var since = 0L

        fun checkStall() {
            val t = since
            if (t != 0L && clock() - t > WRITE_STALL_MS) {
                log("запис клієнту завис — з'єднання закрито")
                runCatching { socket.close() }
            }
        }

        private inline fun timed(block: () -> Unit) {
            since = clock()
            try {
                block()
            } finally {
                since = 0L
            }
        }

        override fun write(b: Int) = timed { out.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) = timed { out.write(b, off, len) }
        override fun flush() = timed { out.flush() }
    }

    private fun serve(c: Socket, out: OutputStream) {
        if (!isLocal(c.inetAddress)) {
            respond(out, 403, "лише локальна мережа\n")
            return
        }
        val line = readHead(c) ?: return respond(out, 400, "поганий запит\n")
        val parts = line.split(' ')
        if (parts.size < 2 || parts[0] != "GET") return respond(out, 405, "лише GET\n")
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        if (path == "/") return respond(out, 200, HELP)
        if (path != "/logs" && path != "/tail") return respond(out, 404, "невідомий шлях\n")
        val who = c.inetAddress.hostAddress ?: "?"
        when (gate.check(who, query["pin"], pin())) {
            PinGate.Verdict.LOCKED -> return respond(out, 429, "забагато невірних PIN, зачекайте ${(gate.lockedForMs(who) + 999) / 1000} с\n")
            PinGate.Verdict.WRONG -> {
                log("невірний PIN з ${c.inetAddress.hostAddress}")
                return respond(out, 403, "невірний PIN\n")
            }
            PinGate.Verdict.OK -> Unit
        }
        log("$path для ${c.inetAddress.hostAddress}")
        c.soTimeout = READ_TIMEOUT_MS
        if (path == "/logs") {
            Diag.log?.flush(1_000)
            out.write(head(200, "application/zip", chunked = false, extra = "Content-Disposition: attachment; filename=\"treadmill-logs.zip\"\r\n"))
            DiagZip.write(out, logDir, extras)
            out.flush()
        } else {
            tail(c, out)
        }
    }

    /** `/tail` — один клієнт: новий витісняє попереднього (його з'єднання закривається). */
    private fun tail(c: Socket, out: OutputStream) {
        val previous = synchronized(this) { tailClient.also { tailClient = c } }
        if (previous != null) {
            log("/tail: попередній клієнт ${previous.inetAddress.hostAddress} витіснений")
            runCatching { previous.close() }
        }
        try {
            tailLoop(c, out)
        } finally {
            synchronized(this) { if (tailClient === c) tailClient = null }
        }
    }

    private fun tailLoop(c: Socket, out: OutputStream) {
        out.write(head(200, "text/plain; charset=utf-8", chunked = true))
        val offsets = HashMap<String, Long>()
        var lastWrite = clock()
        fun current(): List<File> = logDir.listFiles { f -> f.isFile && f.name.endsWith(".log") && !f.name.endsWith(".1.log") }.orEmpty().sortedBy { it.name }
        for (f in current()) {
            val len = f.length()
            val from = (len - TAIL_INITIAL_BYTES).coerceAtLeast(0)
            chunk(out, "==== ${f.name} ====\n".toByteArray())
            chunk(out, readRange(f, from, len))
            offsets[f.name] = len
        }
        out.flush()
        while (isRunning && !c.isClosed && tailClient === c) {
            var any = false
            for (f in current()) {
                val len = f.length()
                var off = offsets[f.name] ?: 0
                if (len < off) off = 0 // ротація: новий файл
                if (len > off) {
                    chunk(out, readRange(f, off, minOf(len, off + MAX_CHUNK)))
                    offsets[f.name] = minOf(len, off + MAX_CHUNK)
                    any = true
                }
            }
            if (any) {
                out.flush()
                lastWrite = clock()
            } else if (clock() - lastWrite > KEEPALIVE_MS) {
                // Перевірка, чи клієнт ще тут: запис у закрите з'єднання кине виняток.
                chunk(out, "# ...\n".toByteArray())
                out.flush()
                lastWrite = clock()
            }
            try {
                Thread.sleep(TAIL_POLL_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
        runCatching {
            out.write("0\r\n\r\n".toByteArray())
            out.flush()
        }
    }

    private fun readRange(f: File, from: Long, to: Long): ByteArray {
        if (to <= from) return ByteArray(0)
        return RandomAccessFile(f, "r").use { r ->
            r.seek(from)
            ByteArray((to - from).toInt()).also { r.readFully(it) }
        }
    }

    private fun chunk(out: OutputStream, data: ByteArray) {
        if (data.isEmpty()) return
        out.write("${Integer.toHexString(data.size)}\r\n".toByteArray())
        out.write(data)
        out.write("\r\n".toByteArray())
    }

    private fun respond(out: OutputStream, code: Int, body: String) {
        try {
            val b = body.toByteArray(Charsets.UTF_8)
            out.write(head(code, "text/plain; charset=utf-8", chunked = false, extra = "Content-Length: ${b.size}\r\n"))
            out.write(b)
            out.flush()
        } catch (_: SocketException) {
            // клієнт уже пішов
        }
    }

    private fun head(code: Int, type: String, chunked: Boolean, extra: String = ""): ByteArray {
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 429 -> "Too Many Requests"
            else -> "Error"
        }
        val te = if (chunked) "Transfer-Encoding: chunked\r\n" else ""
        return "HTTP/1.1 $code $reason\r\nContent-Type: $type\r\n$te${extra}Cache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray()
    }

    /**
     * Рядок запиту; заголовки дочитуються й відкидаються (не більше [MAX_HEAD] байтів і не довше
     * [HEAD_DEADLINE_MS] загалом — повільний клієнт не тримає слот, надсилаючи по байту).
     */
    private fun readHead(c: Socket): String? {
        val input: InputStream = c.getInputStream()
        val deadline = clock() + HEAD_DEADLINE_MS
        val buf = StringBuilder()
        var first: String? = null
        var total = 0
        while (true) {
            val left = deadline - clock()
            if (left <= 0) return null
            c.soTimeout = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val b = try {
                input.read()
            } catch (_: java.net.SocketTimeoutException) {
                return null
            }
            if (b < 0) return first
            if (++total > MAX_HEAD) return null
            if (b == '\n'.code) {
                val l = buf.toString().trimEnd('\r')
                buf.setLength(0)
                if (first == null) first = l else if (l.isEmpty()) return first
                if (first.isEmpty()) return null
            } else {
                buf.append(b.toChar())
            }
        }
    }

    private fun parseQuery(q: String): Map<String, String> = q.split('&').filter { it.isNotEmpty() }.associate { p ->
        val i = p.indexOf('=')
        val k = if (i < 0) p else p.substring(0, i)
        val v = if (i < 0) "" else p.substring(i + 1)
        decode(k) to decode(v)
    }

    private fun decode(s: String) = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: IllegalArgumentException) {
        s
    }

    public companion object {
        public const val DEFAULT_PORT: Int = 8765
        private const val MAX_CLIENTS = 3
        private const val READ_TIMEOUT_MS = 10_000
        private const val HEAD_DEADLINE_MS = 5_000L
        private const val MAX_HEAD = 8 * 1024
        private const val TAIL_INITIAL_BYTES = 16 * 1024L
        private const val MAX_CHUNK = 64 * 1024L
        private const val TAIL_POLL_MS = 500L
        private const val KEEPALIVE_MS = 30_000L
        private const val WRITE_STALL_MS = 30_000L
        private val watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "diag-http-watchdog").apply { isDaemon = true }
        }

        private val HELP = """
            Treadmil: журнал консолі (лише читання, лише локальна мережа).
              GET /logs?pin=PIN  — zip журналів
              GET /tail?pin=PIN  — наживо (curl -N)
        """.trimIndent() + "\n"

        /** Приватні IPv4 (10/8, 172.16/12, 192.168/16), link-local, loopback, IPv6 ULA (fc00::/7). */
        public fun isLocal(a: InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
            if (a is Inet6Address) {
                val b0 = a.address[0].toInt() and 0xFF
                if (b0 and 0xFE == 0xFC) return true
                // IPv4-mapped (::ffff:a.b.c.d)
                val bytes = a.address
                if (bytes.take(10).all { it.toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1) {
                    return isLocal(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
                }
            }
            return false
        }

        /** Адреси планшета в локальній мережі (для екрана). */
        public fun localAddresses(): List<String> = try {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filter { it !is Inet6Address && it.isSiteLocalAddress }
                .map { it.hostAddress }
        } catch (_: SocketException) {
            emptyList()
        }
    }
}
