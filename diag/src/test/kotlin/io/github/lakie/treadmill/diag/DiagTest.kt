package io.github.lakie.treadmill.diag

import io.github.lakie.treadmill.link.Transport
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagTest {
    private val dir: File = Files.createTempDirectory("diag").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    @Test
    fun rotationKeepsTwoFilesWithinLimit() {
        val log = DiagLog(dir, "main", maxBytes = 2_000)
        repeat(200) { log.log("t", "рядок номер $it " + "x".repeat(20)) }
        assertTrue(log.flush())
        assertTrue(log.current.length() <= 2_000)
        assertTrue(log.previous.isFile && log.previous.length() <= 2_000)
        assertEquals(listOf("main.1.log", "main.log"), log.files().map { it.name })
        assertTrue(log.current.readText().contains("рядок номер 199"))
        assertEquals(2, dir.listFiles()!!.size, "лише два файли")
        log.close()
    }

    @Test
    fun logNeverBlocksWhenQueueIsFull() {
        val log = DiagLog(dir, "link", capacity = 4)
        val t0 = System.nanoTime()
        repeat(10_000) { log.log("tx", "кадр $it") }
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L)
        assertTrue(log.flush())
        log.close()
    }

    @Test
    fun lineFormatHasMillisProcessAndTag() {
        val log = DiagLog(dir, "main", clock = { 1_700_000_000_123 })
        log.log("ui", "Старт")
        log.flush()
        val line = log.current.readLines().single()
        assertTrue(Regex("""^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.123 \[main] ui: Старт$""").matches(line), line)
        log.close()
    }

    @Test
    fun secretsAreFiltered() {
        val cases = listOf(
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abc.def" to "eyJhbGci",
            "oauth_token=abcdef123&oauth_token_secret=zzz" to "abcdef123",
            "email ivan.petrenko@gmail.com logged" to "ivan.petrenko",
            "wifi 00:11:22:AA:BB:CC up" to "AA:BB:CC",
            "ticket ST-123456-abcdef-cas" to "ST-123456",
            "ro.serialno=R804X12345" to "R804X12345",
            "password: hunter2" to "hunter2",
            "pin=123456" to "123456",
            "key " + "a1b2c3d4".repeat(5) to "a1b2c3d4a1b2",
        )
        for ((input, secret) in cases) {
            val out = Redact.line(input)
            assertFalse(secret in out, "«$input» → «$out»")
        }
        assertEquals("tx SET_INCLINE spd=40 incl=5 type=A8", Redact.line("tx SET_INCLINE spd=40 incl=5 type=A8"))
        assertEquals("a b", Redact.line("a\nb"))
    }

    @Test
    fun transportLogsCommandsAndOnlyChangesOfNone() {
        val lines = ArrayList<String>()
        val t = DiagTransport(object : Transport {
            override fun read(buffer: ByteArray, timeoutMs: Int) = 0
            override fun write(frame: ByteArray) = Unit
            override fun close() = Unit
        }, { tag, m -> lines += "$tag $m" })
        fun f(cmd: CommandCode, spd: Int, incl: Int, sec: Int = 0) = CommandFrame(spd, incl, cmd.code, seconds = sec, heartRateBpm = 77).encode()
        t.write(f(CommandCode.NONE, 0, 0))
        t.write(f(CommandCode.NONE, 0, 0, sec = 1))
        t.write(f(CommandCode.SET_INCLINE, 40, 5))
        t.write(f(CommandCode.SET_INCLINE, 40, 5))
        t.write(f(CommandCode.NONE, 40, 5, sec = 3))
        t.write(f(CommandCode.NONE, 40, 5, sec = 4))
        assertEquals(4, lines.size, lines.joinToString("\n"))
        assertTrue(lines[1].startsWith("tx SET_INCLINE spd=40 incl=5"))
        assertTrue(lines.none { "77" in it }, "без пульсу")
    }

    @Test
    fun settingsSurviveRestart() {
        val map = HashMap<String, String>()
        val store = object : KeyValueStore {
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String?) {
                if (value == null) map.remove(key) else map[key] = value
            }
        }
        val s1 = DiagServerSettings(store)
        assertFalse(s1.enabled)
        s1.enabled = true
        val pin = s1.pin
        assertTrue(Regex("\\d{6}").matches(pin))
        val s2 = DiagServerSettings(store) // «рестарт процесу»
        assertTrue(s2.enabled)
        assertEquals(pin, s2.pin)
        val fresh = s2.newPin()
        assertEquals(fresh, DiagServerSettings(store).pin)
        s2.enabled = false
        assertFalse(DiagServerSettings(store).enabled)
    }

    @Test
    fun pinGateLocksAfterFailures() {
        var now = 0L
        val g = PinGate({ now })
        repeat(5) { assertEquals(PinGate.Verdict.WRONG, g.check("000000", "123456")) }
        assertEquals(PinGate.Verdict.LOCKED, g.check("123456", "123456"))
        now += 60_000
        assertEquals(PinGate.Verdict.OK, g.check("123456", "123456"))
        assertEquals(PinGate.Verdict.WRONG, g.check(null, "123456"))
    }

    @Test
    fun onlyLocalAddresses() {
        listOf("10.1.2.3", "172.16.0.1", "192.168.1.5", "127.0.0.1", "169.254.1.1", "fe80::1", "fd12::1", "::ffff:192.168.1.5")
            .forEach { assertTrue(DiagServer.isLocal(InetAddress.getByName(it)), it) }
        listOf("8.8.8.8", "172.32.0.1", "2001:db8::1", "::ffff:8.8.8.8")
            .forEach { assertFalse(DiagServer.isLocal(InetAddress.getByName(it)), it) }
    }

    @Test
    fun serverRequiresPinServesZipAndTail() {
        File(dir, "main.log").writeText("рядок main\n")
        File(dir, "link.log").writeText("рядок link\n")
        val server = DiagServer(0, dir, { "123456" }, mapOf("logcat.txt" to { "x@y.com" }), log = {}, bindAddress = InetAddress.getLoopbackAddress())
        server.start()
        try {
            val base = "http://127.0.0.1:${server.boundPort}"
            fun get(path: String): HttpURLConnection = (java.net.URI(base + path).toURL().openConnection() as HttpURLConnection).apply { readTimeout = 5_000 }
            assertEquals(200, get("/").responseCode)
            assertEquals(403, get("/logs").responseCode)
            assertEquals(403, get("/logs?pin=000000").responseCode)
            assertEquals(404, get("/stop?pin=123456").responseCode)
            val zip = get("/logs?pin=123456")
            assertEquals(200, zip.responseCode)
            val names = HashMap<String, String>()
            ZipInputStream(zip.inputStream).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    names[e.name] = z.readBytes().toString(Charsets.UTF_8)
                }
            }
            assertEquals(setOf("link.log", "main.log", "logcat.txt"), names.keys)
            assertEquals("<email>", names["logcat.txt"])

            val tail = get("/tail?pin=123456")
            assertEquals(200, tail.responseCode)
            val reader = tail.inputStream.bufferedReader()
            val seen = StringBuilder()
            while (!seen.contains("рядок link")) seen.appendLine(reader.readLine())
            File(dir, "main.log").appendText("новий рядок\n")
            while (!seen.contains("новий рядок")) seen.appendLine(reader.readLine())
            tail.disconnect()
        } finally {
            server.close()
        }
        assertFalse(server.isRunning)
    }

    @Test
    fun wrongPinsAreRateLimited() {
        val server = DiagServer(0, dir, { "123456" }, log = {}, bindAddress = InetAddress.getLoopbackAddress())
        server.start()
        try {
            val base = "http://127.0.0.1:${server.boundPort}"
            repeat(5) { assertEquals(403, (java.net.URI("$base/logs?pin=1").toURL().openConnection() as HttpURLConnection).responseCode) }
            assertEquals(429, (java.net.URI("$base/logs?pin=123456").toURL().openConnection() as HttpURLConnection).responseCode)
        } finally {
            server.close()
        }
    }
}
