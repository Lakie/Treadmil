package io.github.lakie.treadmill.diag

import org.junit.jupiter.api.Disabled
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * QA (Ламайло): сервер журналу по мережі (7490883, ffbda80, 9e6023e) — PIN на адресу, дедлайн
 * заголовка, один `/tail`, лише локальна мережа. Запити — сирими сокетами (без повторів HTTP-клієнта).
 *
 * Тести з `@Disabled("BUG-…")` падають на e57be88; опис і кроки — у звіті QA.
 */
class QaDiagTest {
    private val dir: File = Files.createTempDirectory("qa-diag").toFile()
    private val logs: MutableList<String> = Collections.synchronizedList(ArrayList())

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun server(): DiagServer =
        DiagServer(0, dir, { "123456" }, log = { logs += it }, bindAddress = InetAddress.getLoopbackAddress()).also { it.start() }

    /** Сирий запит; повертає першу рядок відповіді (або "" — з'єднання закрито без відповіді). */
    private fun raw(port: Int, request: String, timeoutMs: Int = 8_000): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = timeoutMs
        try {
            s.getOutputStream().write(request.toByteArray())
            s.getOutputStream().flush()
            s.getInputStream().bufferedReader().readLine().orEmpty()
        } catch (_: java.io.IOException) {
            ""
        }
    }

    private fun get(port: Int, target: String) = raw(port, "GET $target HTTP/1.1\r\nHost: x\r\n\r\n")

    @Test
    @Disabled("BUG-32: витіснення найстаріших адрес із PinGate знімає активне блокування")
    fun `BUG-32 a locked address stays locked when 256 other addresses are tried`() {
        var now = 0L
        val g = PinGate({ now })
        repeat(5) { g.check("192.168.1.66", "000000", "123456") }
        assertEquals(PinGate.Verdict.LOCKED, g.check("192.168.1.66", "000001", "123456"))
        // Той самий нападник з інших адрес (IPv6 link-local/ULA — скільки завгодно), по одній спробі.
        repeat(256) { g.check("fd00::${Integer.toHexString(it + 1)}", "111111", "123456") }
        assertEquals(PinGate.Verdict.LOCKED, g.check("192.168.1.66", "000002", "123456"), "блокування зникло через витіснення")
    }

    @Test
    fun `correct PIN during a lock is still refused, other addresses and a success elsewhere do not unlock it`() {
        var now = 0L
        val g = PinGate({ now })
        repeat(5) { g.check("a", "x", "123456") }
        assertEquals(PinGate.Verdict.LOCKED, g.check("a", "123456", "123456"))
        assertEquals(PinGate.Verdict.OK, g.check("b", "123456", "123456"))
        assertEquals(PinGate.Verdict.LOCKED, g.check("a", "123456", "123456"))
        now += 59_999
        assertEquals(PinGate.Verdict.LOCKED, g.check("a", "123456", "123456"))
        now += 1
        assertEquals(PinGate.Verdict.OK, g.check("a", "123456", "123456"))
        // Порожній і довший PIN — невірні, без винятків.
        assertEquals(PinGate.Verdict.WRONG, g.check("c", "", "123456"))
        assertEquals(PinGate.Verdict.WRONG, g.check("c", "1234567", "123456"))
        assertEquals(PinGate.Verdict.WRONG, g.check("c", "12345", "123456"))
    }

    @Test
    fun `the PIN never appears in the server log, right or wrong`() {
        File(dir, "main.log").writeText("x\n")
        val s = server()
        try {
            assertTrue(get(s.boundPort, "/logs?pin=654321").startsWith("HTTP/1.1 403"))
            assertTrue(get(s.boundPort, "/logs?pin=123456").startsWith("HTTP/1.1 200"))
        } finally {
            s.close()
        }
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.none { "123456" in it || "654321" in it }, "$logs")
    }

    @Test
    fun `non-GET methods and unknown paths do not consume PIN attempts`() {
        val s = server()
        try {
            repeat(10) { assertTrue(raw(s.boundPort, "POST /logs?pin=000000 HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 405")) }
            repeat(10) { assertTrue(get(s.boundPort, "/logs/../logs?pin=000000").startsWith("HTTP/1.1 404")) }
            assertTrue(get(s.boundPort, "/logs?pin=123456").startsWith("HTTP/1.1 200"))
            // Зламане %-кодування — звичайний невірний PIN, не 500.
            assertTrue(get(s.boundPort, "/logs?pin=%zz").startsWith("HTTP/1.1 403"))
        } finally {
            s.close()
        }
    }

    @Test
    fun `an oversized header is refused with 400`() {
        val s = server()
        try {
            val big = "GET /logs?pin=123456 HTTP/1.1\r\n" + "X-A: " + "a".repeat(9_000) + "\r\n\r\n"
            val reply = raw(s.boundPort, big)
            assertTrue(reply.isEmpty() || reply.startsWith("HTTP/1.1 400"), reply)
        } finally {
            s.close()
        }
    }

    @Test
    fun `a wrong PIN on tail does not evict the owner's live tail`() {
        File(dir, "main.log").writeText("перший\n")
        val s = server()
        try {
            Socket("127.0.0.1", s.boundPort).use { owner ->
                owner.soTimeout = 10_000
                owner.getOutputStream().write("GET /tail?pin=123456 HTTP/1.1\r\n\r\n".toByteArray())
                val r = owner.getInputStream().bufferedReader()
                while (r.readLine()?.contains("перший") != true) Unit
                assertTrue(get(s.boundPort, "/tail?pin=000000").startsWith("HTTP/1.1 403"))
                File(dir, "main.log").appendText("другий\n")
                var line: String?
                do {
                    line = r.readLine()
                } while (line != null && !line.contains("другий"))
                assertTrue(line != null, "потік власника обірвано чужим невірним PIN")
            }
        } finally {
            s.close()
        }
    }

    @Test
    fun `three silent connections hold all slots only until the header deadline`() {
        val s = server()
        val idle = (1..3).map { Socket("127.0.0.1", s.boundPort) }
        try {
            Thread.sleep(200)
            // Усі слоти зайняті мовчунами: запит власника закривається без відповіді.
            assertEquals("", get(s.boundPort, "/"), "4-й клієнт понад MAX_CLIENTS")
            Thread.sleep(5_500)
            assertTrue(get(s.boundPort, "/").startsWith("HTTP/1.1 200"), "слоти звільнено дедлайном заголовка")
        } finally {
            idle.forEach { runCatching { it.close() } }
            s.close()
        }
    }

    @Test
    fun `local address rules - CGNAT, any-address and IPv4-mapped public are not local`() {
        for (a in listOf("100.64.0.1", "0.0.0.0", "::", "::ffff:100.64.0.1", "2001:4860::1", "11.0.0.1", "192.169.0.1")) {
            assertFalse(DiagServer.isLocal(InetAddress.getByName(a)), a)
        }
        for (a in listOf("::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "fc00::1", "fdff::1", "fe80::abcd")) {
            assertTrue(DiagServer.isLocal(InetAddress.getByName(a)), a)
        }
    }

    @Test
    fun `PIN settings - six digits, a new PIN replaces the old one, enabling creates it once`() {
        val m = HashMap<String, String>()
        val st = object : KeyValueStore {
            override fun get(key: String) = m[key]
            override fun put(key: String, value: String?) {
                if (value == null) m.remove(key) else m[key] = value
            }
        }
        val s = DiagServerSettings(st, java.security.SecureRandom.getInstance("SHA1PRNG").apply { setSeed(1) })
        s.enabled = true
        val p1 = s.pin
        assertTrue(Regex("\\d{6}").matches(p1), p1)
        s.enabled = false
        s.enabled = true
        assertEquals(p1, s.pin, "повторне ввімкнення не міняє PIN")
        val p2 = s.newPin()
        assertEquals(p2, s.pin)
        assertTrue(Regex("\\d{6}").matches(p2))
    }
}
