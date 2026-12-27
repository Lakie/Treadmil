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
 * Обмеження спроб PIN: [maxFailures] невдалих за [windowMs] — далі всі запити з PIN відбиваються
 * до кінця вікна (429). Порівняння PIN — за сталий час.
 */
public class PinGate(private val clock: () -> Long, private val maxFailures: Int = 5, private val windowMs: Long = 60_000) {
    private var windowStart = 0L
    private var failures = 0

    public enum class Verdict { OK, WRONG, LOCKED }

    @Synchronized
    public fun check(given: String?, expected: String): Verdict {
        val now = clock()
        if (now - windowStart >= windowMs) {
            windowStart = now
            failures = 0
        }
        if (failures >= maxFailures) return Verdict.LOCKED
        val ok = given != null && MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())
        if (ok) return Verdict.OK
        failures++
        return Verdict.WRONG
    }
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
        val out = c.getOutputStream()
        if (!isLocal(c.inetAddress)) {
            respond(out, 403, "лише локальна мережа\n")
            return
        }
        val line = readHead(c.getInputStream()) ?: return respond(out, 400, "поганий запит\n")
        val parts = line.split(' ')
        if (parts.size < 2 || parts[0] != "GET") return respond(out, 405, "лише GET\n")
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        if (path == "/") return respond(out, 200, HELP)
        if (path != "/logs" && path != "/tail") return respond(out, 404, "невідомий шлях\n")
        when (gate.check(query["pin"], pin())) {
            PinGate.Verdict.LOCKED -> return respond(out, 429, "забагато невірних PIN, зачекайте хвилину\n")
            PinGate.Verdict.WRONG -> {
                log("невірний PIN з ${c.inetAddress.hostAddress}")
                return respond(out, 403, "невірний PIN\n")
            }
            PinGate.Verdict.OK -> Unit
        }
        log("$path для ${c.inetAddress.hostAddress}")
        if (path == "/logs") {
            Diag.log?.flush(1_000)
            out.write(head(200, "application/zip", chunked = false, extra = "Content-Disposition: attachment; filename=\"treadmill-logs.zip\"\r\n"))
            DiagZip.write(out, logDir, extras)
            out.flush()
        } else {
            tail(c, out)
        }
    }

    private fun tail(c: Socket, out: OutputStream) {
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
        while (isRunning && !c.isClosed) {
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

    /** Рядок запиту; заголовки дочитуються й відкидаються (не більше [MAX_HEAD] байтів). */
    private fun readHead(input: InputStream): String? {
        val buf = StringBuilder()
        var first: String? = null
        var total = 0
        while (true) {
            val b = input.read()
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
        private const val MAX_HEAD = 8 * 1024
        private const val TAIL_INITIAL_BYTES = 16 * 1024L
        private const val MAX_CHUNK = 64 * 1024L
        private const val TAIL_POLL_MS = 500L
        private const val KEEPALIVE_MS = 30_000L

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
