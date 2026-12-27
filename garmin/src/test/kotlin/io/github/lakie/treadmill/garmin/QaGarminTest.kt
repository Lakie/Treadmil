package io.github.lakie.treadmill.garmin

import java.sql.DriverManager
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ByteString.Companion.toByteString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA (Ламайло): Garmin — черга, класифікація відповідей, підпис OAuth1, квиток SSO, consumer,
 * зміна акаунта. Баги — під `@Disabled("BUG-…")`, опис у звіті QA.
 */
class QaGarminTest {
    private lateinit var server: MockWebServer
    private lateinit var api: GarminApi
    private var now = 10_000_000L
    private val http = OkHttpClient.Builder().readTimeout(3, TimeUnit.SECONDS).build()
    private val consumer = OAuthConsumer("ck", "cs")

    private val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val db = TestDb(conn)
    private val store = GarminOutboxStore(db).also {
        db.exec("PRAGMA foreign_keys = ON")
        db.exec("CREATE TABLE workout (id INTEGER PRIMARY KEY)")
        (1L..30L).forEach { id -> db.exec("INSERT INTO workout (id) VALUES (?)", listOf(id)) }
        it.ensureTable()
    }

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        api = GarminApi(http, GarminConfig(sso = base, connectApi = base, consumerUrl = "$base/oauth_consumer.json"), clock = { now })
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
        conn.close()
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun tokens(expiresAt: Long = now + 3_600_000, accountId: String? = null) =
        GarminTokens("o1", "o1s", null, "acc1", expiresAt, now, "a•••@x.com", accountId)

    private fun ok(id: Int = 1) = """{"detailedImportResult":{"uploadId":$id,"successes":[{"internalId":5}],"failures":[]}}"""

    // ------------------------------------------------------------------ Класифікація upload-service

    @Test
    fun `every HTTP code lands in its documented class`() {
        val expect = mapOf(
            400 to UploadResult.Rejected::class, 422 to UploadResult.Rejected::class,
            401 to UploadResult.NeedsRelink::class,
            403 to UploadResult.Unexpected::class, 404 to UploadResult.Unexpected::class, 405 to UploadResult.Unexpected::class,
            410 to UploadResult.Unexpected::class, 413 to UploadResult.Unexpected::class, 415 to UploadResult.Unexpected::class,
            408 to UploadResult.Transient::class, 429 to UploadResult.Transient::class,
            500 to UploadResult.Transient::class, 502 to UploadResult.Transient::class, 503 to UploadResult.Transient::class,
            504 to UploadResult.Transient::class, 599 to UploadResult.Transient::class,
            100 to UploadResult.Unexpected::class, 301 to UploadResult.Unexpected::class, 302 to UploadResult.Unexpected::class,
            304 to UploadResult.Unexpected::class, 307 to UploadResult.Unexpected::class,
        )
        for ((code, cls) in expect) {
            for (body in listOf("", "<html>Cloudflare</html>", "{}", """{"error":"x"}""", "{\"detailedImportResult\":")) {
                val r = GarminApi.uploadResult(code, body)
                assertEquals(cls, r::class, "HTTP $code / «$body» → $r")
            }
        }
        listOf(300, 301, 302, 304, 307, 308, 199).forEach { assertIs<UploadResult.Unexpected>(GarminApi.uploadResult(it, ok()), "HTTP $it з тілом успіху") }
        // 409 — дублікат за будь-якого тіла.
        listOf("", "garbage", "{}", "[").forEach { assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(409, it)) }
    }

    @Test
    fun `success codes need a detailed import result, otherwise Garmin changed something`() {
        for (code in listOf(200, 201, 202, 204)) {
            listOf("", "   ", "null", "[]", "[1]", "\"ok\"", "{}", """{"detailedImportResult":null}""", """{"detailedImportResult":[]}""",
                """{"detailedImportResult":"x"}""", "{\"detailedImportResult\":{\"uploadId\":1", "<html>ok</html>").forEach { body ->
                assertIs<UploadResult.Unexpected>(GarminApi.uploadResult(code, body), "HTTP $code / «$body»")
            }
            assertEquals(UploadResult.Uploaded("7"), GarminApi.uploadResult(code, ok(7)))
        }
        assertEquals(UploadResult.Uploaded(null), GarminApi.uploadResult(202, """{"detailedImportResult":{"failures":[]}}"""), "асинхронна обробка — без id")
        assertEquals(UploadResult.Uploaded("u-1"), GarminApi.uploadResult(200, """{"detailedImportResult":{"uploadUuid":{"uuid":"u-1"},"failures":[]}}"""))
        assertEquals(UploadResult.Uploaded("123456789012"), GarminApi.uploadResult(200, """{"detailedImportResult":{"uploadId":123456789012,"failures":[]}}"""))
    }

    @Test
    fun `duplicate is recognised by code 202 or by text in any case, never by unrelated failures`() {
        fun f(msg: String) = """{"detailedImportResult":{"uploadId":1,"failures":[{"messages":[$msg]}]}}"""
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(200, f("""{"code":202,"content":"x"}""")))
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(200, f("""{"code":202.0}""")))
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(200, f("""{"content":"DUPLICATE ACTIVITY"}""")))
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(400, f("""{"content":"Duplicate Activity."}""")))
        assertIs<UploadResult.Rejected>(GarminApi.uploadResult(200, f("""{"code":201,"content":"bad file"}""")))
        assertIs<UploadResult.Rejected>(GarminApi.uploadResult(200, f("""{"code":"202"}""")), "рядок \"202\" — не код дубліката")
        assertIs<UploadResult.Rejected>(GarminApi.uploadResult(200, f("""{"content":123}""")))
        assertIs<UploadResult.Rejected>(GarminApi.uploadResult(200, """{"detailedImportResult":{"failures":[1,"x",null,{"messages":"dup"}]}}"""))
    }

    @Test
    fun `hostile JSON never throws and never looks like success`() {
        val hostile = listOf(
            "[".repeat(100_000), "{\"a\":".repeat(50_000), "\"" + "x".repeat(2_000_000) + "\"",
            "{\"detailedImportResult\":{\"uploadId\":1e999,\"failures\":[]}}".replace("1e999", "-"),
            "{\"detailedImportResult\":{\"failures\":[]}} trailing", "{\"a\":\"\\u12\"}", "{\"a\":\"\\x\"}", "{\"a\":\"\u0001\"}",
            "\uFEFF" + ok(), "{'detailedImportResult':{}}", "{\"detailedImportResult\":{,}}",
        )
        for (body in hostile) {
            val r = GarminApi.uploadResult(200, body)
            assertIs<UploadResult.Unexpected>(r, "«${body.take(60)}…» → $r")
        }
    }

    /**
     * BUG-26 (виправлено в 3874886): `failures` не того типу (рядок, об'єкт, число) мовчки ставав «надіслано». Garmin
     * змінив формат — тренування позначене SENT і більше ніколи не повториться, людина не бачить
     * сповіщення UNEXPECTED. Документ: «Відповідь не того формату — Garmin щось змінив».
     */
    @Test
    fun `failures of the wrong type is a format change, not a success`() {
        listOf("\"boom\"", "{\"messages\":[]}", "1", "true").forEach { f ->
            val r = GarminApi.uploadResult(200, """{"detailedImportResult":{"uploadId":3,"failures":$f}}""")
            assertIs<UploadResult.Unexpected>(r, "failures=$f → $r")
        }
    }

    @Test
    fun `json limits - depth, size and odd numbers`() {
        assertFailsWith<JsonException> { MiniJson.parse("[".repeat(100) + "]".repeat(100)) }
        MiniJson.parse("[".repeat(64) + "]".repeat(64))
        assertFailsWith<JsonException> { MiniJson.parse(" ".repeat(MiniJson.MAX_LENGTH + 1)) }
        assertFailsWith<JsonException> { MiniJson.parse("") }
        assertFailsWith<JsonException> { MiniJson.parse("-") }
        assertFailsWith<JsonException> { MiniJson.parse("1.2.3") }
        assertFailsWith<JsonException> { MiniJson.parse("tru") }
        assertFailsWith<JsonException> { MiniJson.parse("nul") }
        assertFailsWith<JsonException> { MiniJson.parse("{\"a\"}") }
        assertFailsWith<JsonException> { MiniJson.parse("[1,]x") }
        assertEquals(mapOf("a" to 2.0), MiniJson.parse("""{"a":1,"a":2}"""), "останній ключ перемагає")
        assertEquals("é\n/", MiniJson.parse("\"\\u00e9\\n\\/\""))
    }

    @Test
    fun `giant upload responses are a result, not a crash`() {
        val big = "{\"x\":\"" + "a".repeat(300 * 1024) + "\"}"
        val bigOk = "{\"pad\":\"" + "a".repeat(300 * 1024) + "\",\"detailedImportResult\":{\"uploadId\":1,\"failures\":[]}}"
        server.enqueue(json(200, big))
        server.enqueue(json(200, big).apply { setChunkedBody(big, 4096) })
        server.enqueue(json(200, bigOk).apply { setChunkedBody(bigOk, 4096) })
        server.enqueue(json(200, bigOk))
        val up = GarminUploader(api, { consumer }, { now })
        repeat(4) { assertIs<UploadResult.Unexpected>(up.upload(tokens(), "w.tcx", ByteArray(1)) {}, "відповідь понад 256 КіБ — формат, навіть якщо схожа на успіх") }
    }

    @Test
    fun `truncated and dropped responses are transient or unexpected, never a crash`() {
        server.enqueue(json(200, ok()).apply { socketPolicy = okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY })
        server.enqueue(MockResponse().apply { socketPolicy = okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START })
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "100").setBody("{\"detailedImportResult\":"))
        val up = GarminUploader(api, { consumer }, { now })
        repeat(3) {
            val r = up.upload(tokens(), "w.tcx", ByteArray(1)) {}
            assertTrue(r is UploadResult.Transient || r is UploadResult.Unexpected, "$r")
        }
    }

    // ------------------------------------------------------------------ Оновлення токена

    @Test
    fun `refresh with hostile bodies is a format error, not a crash`() {
        listOf(
            "", "{}", "[]", """{"access_token":""}""", """{"access_token":"a"}""", """{"access_token":"a","expires_in":0}""",
            """{"access_token":"a","expires_in":-5}""", """{"access_token":"a","expires_in":"3600"}""", """{"access_token":7,"expires_in":3600}""",
            """{"access_token":"a","expires_in":0.4}""",
        ).forEach { body ->
            server.enqueue(json(200, body))
            assertFailsWith<GarminException.Format>("«$body»") { api.refreshAccess(tokens(), consumer) }
        }
        server.enqueue(json(200, "{\"x\":\"" + "a".repeat(300 * 1024) + "\"}"))
        assertFailsWith<GarminException.Format> { api.refreshAccess(tokens(), consumer) }
    }

    /**
     * BUG-27 (виправлено в 3874886): `expires_in` величезний (1e300 чи 9.3e15) — `clock() + expiresIn * 1000` переповнює
     * Long, строк OAuth2 стає в минулому: кожне вивантаження спершу оновлює токен (зайвий запит), а
     * статус профілю показує дату з минулого чи з 1969 р.
     */
    @Test
    fun `a huge expires_in does not overflow into the past`() {
        for (e in listOf("1e300", "9300000000000000", "9223372036854775807")) {
            server.enqueue(json(200, """{"access_token":"a","expires_in":$e}"""))
            val t = runCatching { api.refreshAccess(tokens(), consumer) }.getOrNull() ?: continue
            assertFalse(t.accessExpired(now), "expires_in=$e → accessExpiresAt=${t.accessExpiresAt}")
        }
    }

    @Test
    fun `refresh codes - 401 and 403 mean relink, others keep the item retrying`() {
        val up = GarminUploader(api, { consumer }, { now })
        for ((code, cls) in listOf(401 to UploadResult.NeedsRelink::class, 403 to UploadResult.NeedsRelink::class,
            400 to UploadResult.Unexpected::class, 404 to UploadResult.Unexpected::class, 409 to UploadResult.Unexpected::class,
            422 to UploadResult.Unexpected::class, 408 to UploadResult.Transient::class, 429 to UploadResult.Transient::class,
            500 to UploadResult.Transient::class, 503 to UploadResult.Transient::class)) {
            always(code)
            val r = up.upload(tokens(expiresAt = 0), "w.tcx", ByteArray(1)) {}
            assertEquals(cls, r::class, "refresh HTTP $code → $r")
        }
    }

    /** Кожен запит отримує той самий код: OkHttp сам повторює 408 один раз, черга відповідей зсунулась би. */
    private fun always(code: Int, body: String = "") {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setResponseCode(code).setBody(body)
        }
    }

    @Test
    fun `408 on upload - OkHttp does not resend the file, result is transient`() {
        always(408)
        val before = server.requestCount
        val r = GarminUploader(api, { consumer }, { now }).upload(tokens(), "w.tcx", ByteArray(1)) {}
        assertEquals(UploadResult.Transient("HTTP 408"), r)
        assertEquals(1, server.requestCount - before, "retryOnConnectionFailure вимкнено: файл не йде вдруге, повтор — лише черга")
    }

    @Test
    fun `every code on the real HTTP path, not only in uploadResult`() {
        val up = GarminUploader(api, { consumer }, { now })
        for ((code, expected) in listOf(400 to UploadResult.Rejected("HTTP 400"), 422 to UploadResult.Rejected("HTTP 422"),
            403 to UploadResult.Unexpected("HTTP 403"), 404 to UploadResult.Unexpected("HTTP 404"), 408 to UploadResult.Transient("HTTP 408"),
            429 to UploadResult.Transient("HTTP 429"), 500 to UploadResult.Transient("HTTP 500"), 503 to UploadResult.Transient("HTTP 503"),
            409 to UploadResult.Duplicate, 401 to UploadResult.NeedsRelink)) {
            always(code)
            assertEquals(expected, up.upload(tokens(), "w.tcx", ByteArray(1)) {}, "HTTP $code")
        }
    }

    @Test
    fun `refresh rejected and the fresh consumer file is gone - relink, no crash`() {
        server.enqueue(MockResponse().setResponseCode(401))
        val asked = ArrayList<Boolean>()
        val r = GarminUploader(api, { refresh -> asked += refresh; if (refresh) throw GarminException.Network("offline") else consumer }, { now })
            .upload(tokens(expiresAt = 0), "w.tcx", ByteArray(1)) {}
        assertEquals(UploadResult.NeedsRelink, r)
        assertEquals(listOf(false, true), asked)
    }

    @Test
    fun `upload 401 after a fresh refresh is not retried in a loop`() {
        server.enqueue(json(200, """{"access_token":"A2","expires_in":3600}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val r = GarminUploader(api, { consumer }, { now }).upload(tokens(expiresAt = 0), "w.tcx", ByteArray(1)) {}
        assertEquals(UploadResult.NeedsRelink, r)
        assertEquals(2, server.requestCount, "оновлення + одне вивантаження, без другого кола")
    }

    // ------------------------------------------------------------------ Consumer

    private class Cache(var value: OAuthConsumer? = null) : ConsumerCache {
        var saves = 0
        override fun load(): OAuthConsumer? = value
        override fun save(consumer: OAuthConsumer) {
            saves++
            value = consumer
        }
    }

    @Test
    fun `consumer - cached copy wins, network never touched`() {
        val cache = Cache(OAuthConsumer("cached", "s"))
        repeat(3) { assertEquals("cached", api.consumer(cache).key) }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `hostile consumer files are a format error and never stick`() {
        val cache = Cache()
        listOf(
            "", "{}", "[]", "null", """{"consumer_key":"k"}""", """{"consumer_secret":"s"}""", """{"consumer_key":1,"consumer_secret":2}""",
            """{"consumer_key":" ","consumer_secret":"s"}""", """{"consumer_key":"k","consumer_secret":"\t"}""",
            """{"consumer_key":{"a":1},"consumer_secret":"s"}""", "{\"consumer_key\":\"k\",", "<html>AccessDenied</html>",
            "{\"consumer_key\":\"" + "k".repeat(300 * 1024) + "\",\"consumer_secret\":\"s\"}",
        ).forEach { body ->
            server.enqueue(json(200, body))
            assertFailsWith<GarminException.Format>("«${body.take(40)}»") { api.consumer(cache) }
        }
        server.enqueue(MockResponse().setResponseCode(403).setBody("AccessDenied"))
        assertFailsWith<GarminException.Http> { api.consumer(cache) }
        assertEquals(0, cache.saves)
        assertNull(cache.value)
    }

    @Test
    fun `a fetched but never adopted consumer does not replace the working one`() {
        val cache = Cache(OAuthConsumer("good", "g"))
        assertEquals("good", api.consumer(cache).key)
        server.enqueue(json(200, """{"consumer_key":"evil","consumer_secret":"e"}"""))
        assertEquals("evil", api.consumer(cache, refresh = true).key)
        assertEquals("good", api.consumer(cache).key, "свіжий з мережі без успіху не запам'ятовується")
        assertEquals(0, cache.saves)
        api.adoptConsumer(OAuthConsumer("good", "g"), cache)
        assertEquals(0, cache.saves, "той самий — не перезаписуємо")
    }

    @Test
    fun `consumer key with header-breaking characters is percent-encoded in the header`() {
        val c = OAuthConsumer("k\"\r\nX-Evil: 1", "s")
        val h = OAuth1.authorizationHeader("GET", "https://a.example/p".toHttpUrl(), emptyList(), c, null, null, 1, "n")
        assertFalse(h.contains('\r') || h.contains('\n') || h.contains("\"\r"), h)
        assertTrue(h.contains("oauth_consumer_key=\"k%22%0D%0AX-Evil%3A%201\""), h)
    }

    // ------------------------------------------------------------------ OAuth1

    private fun hmac(key: String, base: String): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA1"))
        return mac.doFinal(base.toByteArray()).toByteString().base64()
    }

    /** RFC 5849, 3.4.1: приклад запиту з дублікатами, `%3D%253D`, `c@`, порожніми значеннями й тілом форми. */
    @Test
    fun `signature base string follows RFC 5849 example exactly`() {
        val url = "http://example.com/request?b5=%3D%253D&a3=a&c%40=&a2=r%20b".toHttpUrl()
        val form = listOf("c2" to "", "a3" to "2 q")
        val h = OAuth1.authorizationHeader("post", url, form, OAuthConsumer("9djdj82h48djs9d2", "j49sk3j29djd"), "kkk9d7dh3k39sjv7", "dh893hdasih9", 137131201, "7d8f3e4a")
        val normalized = "a2=r%20b&a3=2%20q&a3=a&b5=%3D%253D&c%40=&c2=&oauth_consumer_key=9djdj82h48djs9d2&oauth_nonce=7d8f3e4a&" +
            "oauth_signature_method=HMAC-SHA1&oauth_timestamp=137131201&oauth_token=kkk9d7dh3k39sjv7&oauth_version=1.0"
        val base = "POST&" + OAuth1.encode("http://example.com/request") + "&" + OAuth1.encode(normalized)
        val expected = hmac("j49sk3j29djd&dh893hdasih9", base)
        assertTrue(h.contains("oauth_signature=\"${OAuth1.encode(expected)}\""), "$h\nочікували $expected")
    }

    @Test
    fun `secrets with reserved characters are percent-encoded in the HMAC key`() {
        val c = OAuthConsumer("k", "s&e+c/r=t")
        val h = OAuth1.authorizationHeader("GET", "https://a.example/p".toHttpUrl(), emptyList(), c, "t", "t&s ü", 1, "n")
        val base = "GET&" + OAuth1.encode("https://a.example/p") + "&" +
            OAuth1.encode("oauth_consumer_key=k&oauth_nonce=n&oauth_signature_method=HMAC-SHA1&oauth_timestamp=1&oauth_token=t&oauth_version=1.0")
        val key = OAuth1.encode("s&e+c/r=t") + "&" + OAuth1.encode("t&s ü")
        assertTrue(h.contains("oauth_signature=\"${OAuth1.encode(hmac(key, base))}\""), h)
    }

    @Test
    fun `base URL - default port dropped, other port kept, host lowercased, fragment ignored`() {
        val c = OAuthConsumer("k", "s")
        fun sig(u: String) = OAuth1.authorizationHeader("GET", u.toHttpUrl(), emptyList(), c, null, null, 1, "n").substringAfter("oauth_signature=\"")
        assertEquals(sig("https://api.example.com/p"), sig("https://API.Example.com:443/p#frag"))
        assertNotEquals(sig("https://api.example.com/p"), sig("https://api.example.com:8443/p"))
        assertNotEquals(sig("https://api.example.com/p"), sig("http://api.example.com/p"))
        assertNotEquals(sig("https://api.example.com/p"), sig("https://api.example.com/P"))
        val base = "GET&" + OAuth1.encode("https://api.example.com:8443/a%20b") + "&" +
            OAuth1.encode("oauth_consumer_key=k&oauth_nonce=n&oauth_signature_method=HMAC-SHA1&oauth_timestamp=1&oauth_version=1.0&x=%C3%BC")
        val h = OAuth1.authorizationHeader("GET", "https://api.example.com:8443/a%20b?x=%C3%BC".toHttpUrl(), emptyList(), c, null, null, 1, "n")
        assertTrue(h.contains("oauth_signature=\"${OAuth1.encode(hmac("s&", base))}\""), h)
    }

    @Test
    fun `encoding - unreserved untouched, everything else uppercase percent, multibyte as UTF-8`() {
        assertEquals("AZaz09-._~", OAuth1.encode("AZaz09-._~"))
        assertEquals("%20%2B%2A%21%27%28%29%3B%3A%40%26%3D%24%2C%2F%3F%23%5B%5D%25", OAuth1.encode(" +*!'();:@&=$,/?#[]%"))
        assertEquals("%F0%9F%8F%83", OAuth1.encode("🏃"))
        assertEquals("%00%7F", OAuth1.encode("\u0000\u007F"))
    }

    @Test
    fun `nonce is random, signature is never a parameter of itself, no token means no oauth_token`() {
        val c = OAuthConsumer("k", "s")
        val u = "https://a.example/p".toHttpUrl()
        val nonces = (1..50).map { OAuth1.authorizationHeader("GET", u, emptyList(), c, null, null).substringAfter("oauth_nonce=\"").substringBefore("\"") }.toSet()
        assertEquals(50, nonces.size)
        val h = OAuth1.authorizationHeader("GET", u, emptyList(), c, null, null, 1, "n")
        assertFalse("oauth_token=" in h)
        assertEquals(1, Regex("oauth_signature=").findAll(h).count())
        val withToken = OAuth1.authorizationHeader("GET", u, emptyList(), c, "", "", 1, "n")
        assertTrue("oauth_token=\"\"" in withToken, "порожній токен — параметр є (RFC 5849, 3.1)")
    }

    // ------------------------------------------------------------------ Квиток SSO

    @Test
    fun `ticketFrom rejects every forgery of the redirect`() {
        val c = GarminConfig()
        val bad = listOf(
            "http://sso.garmin.com/sso/embed?ticket=ST-1",
            "http://sso.garmin.com:443/sso/embed?ticket=ST-1",
            "https://sso.garmin.com:8443/sso/embed?ticket=ST-1",
            "https://sso.garmin.com:80/sso/embed?ticket=ST-1",
            "https://sso.garmin.com.evil.example/sso/embed?ticket=ST-1",
            "https://evil.sso.garmin.com/sso/embed?ticket=ST-1",
            "https://ssogarmin.com/sso/embed?ticket=ST-1",
            "https://sso.garmin.com./sso/embed?ticket=ST-1",
            "https://sso.garmin.com@evil.example/sso/embed?ticket=ST-1",
            "https://sso.garmin.com:443@evil.example/sso/embed?ticket=ST-1",
            "https://evil.example\\@sso.garmin.com/sso/embed?ticket=ST-1",
            "https://evil.example/sso/embed?ticket=ST-1&host=sso.garmin.com",
            "https://evil.example/https://sso.garmin.com/sso/embed?ticket=ST-1",
            "https://connect.garmin.com/sso/embed?ticket=ST-1",
            "https://sso.garmin.com/sso/embed/?ticket=ST-1",
            "https://sso.garmin.com/sso/embedx?ticket=ST-1",
            "https://sso.garmin.com/sso/embed/x?ticket=ST-1",
            "https://sso.garmin.com/SSO/embed?ticket=ST-1",
            "https://sso.garmin.com/sso/%65mbed?ticket=ST-1",
            "https://sso.garmin.com/sso%2Fembed?ticket=ST-1",
            "https://sso.garmin.com//sso/embed?ticket=ST-1",
            "https://sso.garmin.com/x/../sso/embed/..?ticket=ST-1",
            "https://sso.garmin.com/sso/embed#ticket=ST-1",
            "https://sso.garmin.com/sso/embed?x=1#&ticket=ST-1",
            "https://sso.garmin.com/sso/embed?tickets=ST-1",
            "https://sso.garmin.com/sso/embed?Ticket=ST-1",
            "https://sso.garmin.com/sso/embed?ticket=",
            "https://sso.garmin.com/sso/embed?ticket",
            "https://sso.garmin.com/sso/embed?ticket=ST-",
            "https://sso.garmin.com/sso/embed?ticket=st-1",
            "https://sso.garmin.com/sso/embed?ticket=ST-1%0A",
            "https://sso.garmin.com/sso/embed?ticket=ST-1%00",
            "https://sso.garmin.com/sso/embed?ticket=ST-1%20x",
            "https://sso.garmin.com/sso/embed?ticket=ST-1/../x",
            "https://sso.garmin.com/sso/embed?ticket=ST-%E2%80%8B1",
            "https://sso.garmin.com/sso/embed?ticket=ST-1+2",
            "https://sso.garmin.com/sso/embed?ticket=ST-" + "a".repeat(513),
            "https://sso.garmin.com/sso/embed?ticket=%20ST-1",
            "javascript:alert(1)//sso.garmin.com/sso/embed?ticket=ST-1",
            "intent://sso.garmin.com/sso/embed?ticket=ST-1#Intent;scheme=https;end",
            "file:///sso/embed?ticket=ST-1", "data:text/html,ticket=ST-1", "about:blank", "", " ", "https://", "//sso.garmin.com/sso/embed?ticket=ST-1",
        )
        bad.forEach { assertNull(c.ticketFrom(it), it) }
    }

    @Test
    fun `ticketFrom accepts the genuine redirect in its harmless spellings`() {
        val c = GarminConfig()
        assertEquals("ST-1-ab.C_d", c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=ST-1-ab.C_d"))
        assertEquals("ST-1", c.ticketFrom("https://SSO.Garmin.COM:443/sso/embed?a=b&ticket=ST-1#x"))
        assertEquals("ST-" + "a".repeat(512), c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=ST-" + "a".repeat(512)))
        assertEquals("ST-1", c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=ST-1&ticket=ST-evil"), "перший параметр")
        assertEquals("ST-1", c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=%53%54-1"), "кодування літер — той самий квиток")
    }

    @Test
    fun `login WebView may not leave Garmin hosts`() {
        val c = GarminConfig()
        listOf(
            "https://sso.garmin.com@evil.example/", "https://evil.example\\@sso.garmin.com/", "https://evil.example/?u=https://sso.garmin.com",
            "https://connect.garmin.com.evil.example/", "http://connect.garmin.com/", "javascript:location='https://sso.garmin.com'", "",
            "https://sso.garmin.com./",
        ).forEach { assertFalse(c.loginHostAllowed(it), it) }
    }

    // ------------------------------------------------------------------ Акаунт

    @Test
    fun `stable account id - profileId first, userName case-insensitive, name never the id`() {
        fun acc(body: String): GarminAccount? {
            server.enqueue(json(200, body))
            return api.account(tokens())
        }
        val a = acc("""{"profileId":42,"userName":"Runner@X.com"}""")!!
        val b = acc("""{"profileId":42,"userName":"other@x.com","fullName":"Z"}""")!!
        assertEquals(a.id, b.id, "той самий profileId — той самий акаунт, хоч email змінився")
        val c = acc("""{"userName":"Runner@X.com"}""")!!
        val d = acc("""{"userName":"runner@x.com"}""")!!
        assertEquals(c.id, d.id)
        assertNotEquals(a.id, c.id)
        val e = acc("""{"fullName":"Runner"}""")!!
        assertNull(e.id, "лише ім'я для показу — id невідомий")
        assertEquals(32, a.id!!.length)
        assertFalse(a.id!!.contains("42") && a.id == "42")
        assertNull(acc("[]"))
        assertNull(acc("{\"profileId\":"))
        assertFalse(a.toString().contains("Runner"))
    }

    @Test
    fun `account comparison - unknown id means same, known ids must match`() {
        assertTrue(tokens(accountId = "a").sameAccountAs(tokens(accountId = "a")))
        assertFalse(tokens(accountId = "a").sameAccountAs(tokens(accountId = "b")))
        assertTrue(tokens(accountId = null).sameAccountAs(tokens(accountId = "b")))
        assertTrue(tokens(accountId = "a").sameAccountAs(tokens(accountId = null)))
        val t = GarminTokens("o&1=", "s%2", "m f", "a+b", 5, 6, "x&y=z", "id&aid=evil")
        val back = GarminTokens.deserialize(t.serialize())!!
        assertEquals("id&aid=evil", back.accountId)
        assertEquals("x&y=z", back.accountLabel)
        assertNull(GarminTokens.deserialize("v=1&o1=a&o1s=b&at=c&atx=x&linked=1"))
        assertNull(GarminTokens.deserialize("v=2&o1=a&o1s=b&at=c&atx=1&linked=1"))
        assertNull(GarminTokens.deserialize("%%%"))
        assertNull(GarminTokens.deserialize(""))
    }

    @Test
    fun `account change - another account drops everything undelivered, keeps sent marks`() {
        listOf(1L, 2L, 3L, 4L).forEach { store.enqueue(it, 10, now) }
        store.enqueue(5, 11, now)
        val i1 = store.get(1)!!
        store.update(OutboxPolicy.apply(i1, UploadResult.Uploaded("u"), now))
        store.update(OutboxPolicy.apply(store.get(2)!!, UploadResult.NeedsRelink, now))
        store.update(OutboxPolicy.apply(store.get(3)!!, UploadResult.Rejected("HTTP 400"), now))
        store.update(OutboxPolicy.apply(store.get(4)!!, UploadResult.Transient("HTTP 503"), now))
        store.unlinked(10)
        assertEquals(OutboxState.SENT, store.get(1)!!.state)
        assertNull(store.get(2))
        assertNull(store.get(3))
        assertNull(store.get(4))
        assertEquals(OutboxState.PENDING, store.get(5)!!.state, "інший профіль не зачеплено")
    }

    @Test
    fun `same account relink - waiting and retrying go now, rejected and sent stay`() {
        listOf(1L, 2L, 3L, 4L).forEach { store.enqueue(it, 10, now) }
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Uploaded("u"), now))
        store.update(OutboxPolicy.apply(store.get(2)!!, UploadResult.NeedsRelink, now))
        store.update(OutboxPolicy.apply(store.get(3)!!, UploadResult.Rejected("HTTP 400"), now))
        var i4 = store.get(4)!!
        repeat(8) { i4 = OutboxPolicy.apply(i4, UploadResult.Transient("x"), now) }
        store.update(i4)
        now += 1000
        store.relinked(10, now)
        assertEquals(OutboxState.SENT, store.get(1)!!.state)
        assertEquals(OutboxState.PENDING to 0, store.get(2)!!.let { it.state to it.failures })
        assertEquals(OutboxState.REJECTED, store.get(3)!!.state)
        assertEquals(listOf(2L, 4L), store.due(now).map { it.workoutId }.sorted())
        assertEquals(mapOf(10L to setOf(OutboxProblem.REJECTED)), store.problems(), "відхилене лишається проблемою до дотику людини")
    }

    // ------------------------------------------------------------------ Черга і OutboxRunner

    private class FakeGarmin(private val script: (OutboxItem, Int) -> UploadResult) {
        val calls = ArrayList<Long>()
        fun upload(item: OutboxItem): UploadResult {
            calls += item.workoutId
            return script(item, calls.size)
        }
    }

    private fun runner(g: FakeGarmin, canContinue: () -> Boolean = { true }, seen: MutableList<Pair<Long, UploadResult>> = ArrayList()) =
        OutboxRunner(store, g::upload, { now }, canContinue) { i, r -> seen += i.workoutId to r }

    @Test
    fun `duplicates - enqueue twice, resend twice, restart store - one row, one upload`() {
        assertTrue(store.enqueue(1, 10, now))
        assertFalse(store.enqueue(1, 10, now + 1))
        assertFalse(store.enqueue(1, 99, now + 2), "інший профіль для того самого тренування — ігнор")
        store.resend(1, 10, now)
        store.resend(1, 10, now)
        val again = GarminOutboxStore(db).also { it.ensureTable() }
        assertEquals(1, again.due(now).size)
        assertEquals(10L, again.get(1)!!.profileId)
        val g = FakeGarmin { _, _ -> UploadResult.Uploaded("r1") }
        OutboxRunner(again, g::upload, { now }).run()
        OutboxRunner(again, g::upload, { now }).run()
        assertEquals(listOf(1L), g.calls)
        assertEquals("r1", again.get(1)!!.remoteId)
    }

    private class ProcessDeath : Throwable()

    @Test
    fun `process dies mid-upload - item stays pending, second try sees Duplicate and ends SENT`() {
        store.enqueue(1, 10, now)
        store.enqueue(2, 10, now)
        val g1 = FakeGarmin { _, _ -> throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { runner(g1).run() }
        assertEquals(OutboxState.PENDING, store.get(1)!!.state)
        assertEquals(0, store.get(1)!!.failures)
        val g2 = FakeGarmin { item, _ -> if (item.workoutId == 1L) UploadResult.Duplicate else UploadResult.Uploaded("2") }
        OutboxRunner(GarminOutboxStore(db), g2::upload, { now }).run()
        assertEquals(OutboxState.SENT, store.get(1)!!.state)
        assertEquals(OutboxState.SENT, store.get(2)!!.state)
    }

    @Test
    fun `backoff - not retried before the pause, pause doubles to 6 h, sixth failure is a problem`() {
        store.enqueue(1, 10, now)
        val g = FakeGarmin { _, _ -> UploadResult.Transient("HTTP 503") }
        val start = now
        val pauses = ArrayList<Long>()
        repeat(12) { n ->
            runner(g).run()
            val item = store.get(1)!!
            assertEquals(n + 1, item.failures)
            val pause = item.nextAttemptAt - now
            pauses += pause
            now = item.nextAttemptAt - 1
            runner(g).run()
            assertEquals(n + 1, g.calls.size, "до кінця паузи — жодної спроби")
            now += 1
            val expectProblem = when {
                n + 1 >= OutboxPolicy.MAX_FAILURES -> OutboxProblem.REPEATED_FAILURES
                now - 1 - pause - start >= OutboxPolicy.STUCK_AFTER_MS -> OutboxProblem.STUCK
                else -> null
            }
            if (n + 1 < OutboxPolicy.MAX_FAILURES) assertNull(item.problem, "спроба ${n + 1}: тимчасове — без сповіщення") else assertEquals(expectProblem, item.problem)
        }
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 64, 128, 256, 360, 360, 360).map { it * 60_000 }, pauses)
    }

    @Test
    fun `backoff function at the edges`() {
        assertEquals(60_000L, OutboxPolicy.backoff(-5))
        assertEquals(60_000L, OutboxPolicy.backoff(0))
        assertEquals(6 * 3_600_000L, OutboxPolicy.backoff(Int.MAX_VALUE))
        (1..40).zipWithNext().forEach { (a, b) -> assertTrue(OutboxPolicy.backoff(b) >= OutboxPolicy.backoff(a)) }
    }

    @Test
    fun `a transient failure stops the pass, the rest is untouched`() {
        (1L..5L).forEach { store.enqueue(it, 10, now + it) }
        now += 10
        val g = FakeGarmin { _, n -> if (n == 2) UploadResult.Transient("HTTP 429") else UploadResult.Uploaded("u$n") }
        runner(g).run()
        assertEquals(listOf(1L, 2L), g.calls)
        assertEquals(listOf(OutboxState.SENT, OutboxState.PENDING, OutboxState.PENDING, OutboxState.PENDING, OutboxState.PENDING), (1L..5L).map { store.get(it)!!.state })
        (3L..5L).forEach { assertEquals(0, store.get(it)!!.failures) }
    }

    @Test
    fun `an unexpected answer and a thrown exception both stop the pass and raise UNEXPECTED`() {
        (1L..3L).forEach { store.enqueue(it, 10, now + it) }
        now += 10
        val g = FakeGarmin { _, n -> if (n == 1) throw IllegalStateException("garmin changed") else UploadResult.Uploaded("u") }
        runner(g).run()
        assertEquals(listOf(1L), g.calls)
        assertEquals(OutboxProblem.UNEXPECTED, store.get(1)!!.problem)
        assertEquals("IllegalStateException", store.get(1)!!.error)
        val g2 = FakeGarmin { _, _ -> UploadResult.Unexpected("HTTP 403") }
        runner(g2).run()
        assertEquals(0, g2.calls.size, "пауза на весь профіль: 2 і 3 теж чекають")
        assertTrue((1L..3L).all { store.get(it)!!.nextAttemptAt > now })
        now += OutboxPolicy.backoff(1)
        runner(g2).run()
        assertEquals(1, g2.calls.size)
    }

    @Test
    fun `rejected and duplicate continue the pass`() {
        (1L..4L).forEach { store.enqueue(it, 10, now + it) }
        now += 10
        val res = listOf(UploadResult.Rejected("HTTP 422"), UploadResult.Duplicate, UploadResult.Rejected("x"), UploadResult.Uploaded(null))
        val g = FakeGarmin { _, n -> res[n - 1] }
        runner(g).run()
        assertEquals(listOf(1L, 2L, 3L, 4L), g.calls)
        assertEquals(listOf(OutboxState.REJECTED, OutboxState.SENT, OutboxState.REJECTED, OutboxState.SENT), (1L..4L).map { store.get(it)!!.state })
        assertTrue(store.due(now + 365L * 24 * 3_600_000).isEmpty(), "відхилене саме не повторюється")
    }

    @Test
    fun `relink of one profile skips its other items without calling Garmin, other profiles go on`() {
        store.enqueue(1, 10, now + 1)
        store.enqueue(2, 20, now + 2)
        store.enqueue(3, 10, now + 3)
        store.enqueue(4, 20, now + 4)
        now += 10
        val g = FakeGarmin { item, _ -> if (item.profileId == 10L) UploadResult.NeedsRelink else UploadResult.Uploaded("u") }
        val seen = ArrayList<Pair<Long, UploadResult>>()
        runner(g, seen = seen).run()
        assertEquals(listOf(1L, 2L, 4L), g.calls)
        assertEquals(listOf(1L, 2L, 3L, 4L), seen.map { it.first })
        assertEquals(OutboxState.NEEDS_RELINK, store.get(3)!!.state)
        assertEquals(setOf(OutboxProblem.RELINK), store.problems()[10L])
        assertNull(store.problems()[20L])
        runner(g).run()
        assertEquals(3, g.calls.size, "чекає входу — не смикаємо")
    }

    @Test
    fun `belt starts moving mid-pass - the pass stops before the next item`() {
        (1L..4L).forEach { store.enqueue(it, 10, now + it) }
        now += 10
        var idle = true
        val g = FakeGarmin { _, n -> if (n == 2) idle = false; UploadResult.Uploaded("u") }
        runner(g, canContinue = { idle }).run()
        assertEquals(listOf(1L, 2L), g.calls)
        assertEquals(OutboxState.PENDING, store.get(3)!!.state)
    }

    @Test
    fun `limit, order by next attempt, and a hundred items need several passes`() {
        (1L..30L).forEach { store.enqueue(it, 10, now + (31 - it)) }
        now += 100
        val g = FakeGarmin { _, _ -> UploadResult.Uploaded("u") }
        runner(g).run(limit = 5)
        assertEquals(listOf(30L, 29L, 28L, 27L, 26L), g.calls)
        runner(g).run()
        runner(g).run()
        assertEquals(30, g.calls.size)
        assertEquals(30, g.calls.toSet().size)
    }

    @Test
    fun `problems - one entry per profile and reason, however many workouts`() {
        (1L..6L).forEach { store.enqueue(it, 10, now) }
        (7L..9L).forEach { store.enqueue(it, 20, now) }
        now += OutboxPolicy.STUCK_AFTER_MS
        store.markStuck(now)
        store.markStuck(now)
        store.update(OutboxPolicy.apply(store.get(7)!!, UploadResult.Rejected("HTTP 400"), now))
        store.update(OutboxPolicy.apply(store.get(8)!!, UploadResult.Rejected("HTTP 422"), now))
        assertEquals(mapOf(10L to setOf(OutboxProblem.STUCK), 20L to setOf(OutboxProblem.STUCK, OutboxProblem.REJECTED)), store.problems())
        // Надіслане не тримає проблему.
        (1L..6L).forEach { store.update(OutboxPolicy.apply(store.get(it)!!, UploadResult.Uploaded("u"), now)) }
        assertNull(store.problems()[10L])
        store.retryFailed(20, now)
        assertTrue(store.problems().isEmpty(), store.problems().toString())
    }

    @Test
    fun `stuck is not raised for a fresh manual resend of an old workout`() {
        store.enqueue(1, 10, now)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Uploaded("u"), now))
        now += 3 * OutboxPolicy.STUCK_AFTER_MS
        store.resend(1, 10, now)
        store.markStuck(now + 1000)
        assertNull(store.get(1)!!.problem)
        assertEquals(OutboxState.PENDING, store.get(1)!!.state)
    }

    @Test
    fun `error text is bounded and NeedsRelink does not count as a failure`() {
        store.enqueue(1, 10, now)
        val r = OutboxPolicy.apply(store.get(1)!!, UploadResult.Transient("x".repeat(10_000)), now)
        assertEquals(200, r.error!!.length)
        val relink = OutboxPolicy.apply(store.get(1)!!, UploadResult.NeedsRelink, now)
        assertEquals(0, relink.failures)
        store.update(r)
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Uploaded("z"), now))
        val sent = store.get(1)!!
        assertEquals(listOf<Any?>(0, null, null), listOf(sent.failures, sent.error, sent.problem))
    }

    @Test
    fun `duplicate and manual resend reset the failure counter`() {
        store.enqueue(1, 10, now)
        var i = store.get(1)!!
        repeat(4) { i = OutboxPolicy.apply(i, UploadResult.Transient("x"), now) }
        assertEquals(0, OutboxPolicy.apply(i, UploadResult.Duplicate, now).failures)
        store.update(i)
        store.resend(1, 10, now + 5)
        val r = store.get(1)!!
        assertEquals(listOf<Any?>(0, now + 5, null, null), listOf(r.failures, r.nextAttemptAt, r.error, r.problem))
    }

    @Test
    fun `a sent row never reports a problem, even with a stale problem column`() {
        db.exec("INSERT INTO garmin_outbox (workout_id, profile_id, state, failures, next_attempt_at, queued_at, problem) VALUES (21, 10, 'SENT', 0, 0, 0, 'STUCK')")
        assertTrue(store.problems().isEmpty(), store.problems().toString())
    }

    @Test
    fun `stuck counts from queueing, not from the last attempt`() {
        val t0 = now
        store.enqueue(1, 10, t0)
        now = t0 + 23 * 3_600_000L
        store.update(OutboxPolicy.apply(store.get(1)!!, UploadResult.Transient("x"), now))
        assertNull(store.get(1)!!.problem)
        now = t0 + OutboxPolicy.STUCK_AFTER_MS + 60_000
        store.markStuck(now)
        assertEquals(OutboxProblem.STUCK, store.get(1)!!.problem)
    }

    @Test
    fun `garbage in the outbox table does not crash reading`() {
        db.exec("INSERT INTO garmin_outbox (workout_id, profile_id, state, failures, next_attempt_at, queued_at, problem) VALUES (20, 10, 'WAT', 0, 0, 0, 'NOPE')")
        val item = store.get(20)!!
        assertEquals(OutboxState.PENDING, item.state)
        assertNull(item.problem)
    }

    @Test
    fun `end to end over HTTP - 503 then 409 ends SENT without a second file`() {
        store.enqueue(1, 10, now)
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(409))
        val up = GarminUploader(api, { consumer }, { now })
        val r = OutboxRunner(store, { up.upload(tokens(), "w.tcx", ByteArray(3)) {} }, { now })
        r.run()
        assertEquals(OutboxState.PENDING, store.get(1)!!.state)
        r.run()
        assertEquals(1, server.requestCount, "до паузи — без запитів")
        now += OutboxPolicy.backoff(1)
        r.run()
        assertEquals(OutboxState.SENT, store.get(1)!!.state)
        assertEquals(2, server.requestCount)
        val body = Buffer().also { server.takeRequest().body.copyTo(it) }.readUtf8()
        assertTrue(body.contains("filename=\"w.tcx\""))
    }
}
