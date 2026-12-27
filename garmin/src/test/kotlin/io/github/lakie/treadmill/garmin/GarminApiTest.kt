package io.github.lakie.treadmill.garmin

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: GarminApi
    private var now = 1_000_000L
    private val http = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build()
    private val consumer = OAuthConsumer("ck", "cs")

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
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun tokens(expiresAt: Long = now + 3_600_000) = GarminTokens("o1", "o1s", "mfa1", "acc1", expiresAt, now, "a•••@x.com")

    @Test
    fun consumerIsFetchedOnceAndCached() {
        server.enqueue(json(200, """{"consumer_key":"k","consumer_secret":"s"}"""))
        var saved: OAuthConsumer? = null
        val cache = object : ConsumerCache {
            override fun load(): OAuthConsumer? = null
            override fun save(consumer: OAuthConsumer) { saved = consumer }
        }
        val c = api.consumer(cache)
        assertEquals("k" to "s", c.key to c.secret)
        assertEquals("k", saved?.key)
        api.consumer(cache)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun consumerFallsBackToCacheWhenFileIsGone() {
        server.enqueue(MockResponse().setResponseCode(404))
        val cache = object : ConsumerCache {
            override fun load() = OAuthConsumer("old", "olds")
            override fun save(consumer: OAuthConsumer) = Unit
        }
        assertEquals("old", api.consumer(cache).key)
    }

    @Test
    fun consumerWithoutCacheReportsFormat() {
        server.enqueue(json(200, """{"something":"else"}"""))
        assertFailsWith<GarminException.Format> { api.consumer() }
    }

    @Test
    fun ticketExchangeSignsRequestsAndReturnsTokens() {
        server.enqueue(MockResponse().setBody("oauth_token=T1&oauth_token_secret=S1&mfa_token=M1&mfa_expiration_timestamp=2027-01-01"))
        server.enqueue(json(200, """{"scope":"x","access_token":"A1","refresh_token":"R1","expires_in":3600,"token_type":"Bearer"}"""))
        val t = api.exchangeTicket("ST-1-abc", consumer)
        assertEquals(listOf("T1", "S1", "M1", "A1"), listOf(t.oauth1Token, t.oauth1Secret, t.mfaToken, t.accessToken))
        assertEquals(now + 3_600_000, t.accessExpiresAt)

        val pre = server.takeRequest()
        assertEquals("GET", pre.method)
        assertEquals("/oauth-service/oauth/preauthorized", pre.requestUrl!!.encodedPath)
        assertEquals("ST-1-abc", pre.requestUrl!!.queryParameter("ticket"))
        assertEquals("${server.url("/").toString().trimEnd('/')}/sso/embed", pre.requestUrl!!.queryParameter("login-url"))
        assertEquals("com.garmin.android.apps.connectmobile", pre.getHeader("User-Agent"))
        val auth1 = pre.getHeader("Authorization")!!
        assertTrue(auth1.startsWith("OAuth ") && "oauth_consumer_key=\"ck\"" in auth1 && "oauth_token=" !in auth1, auth1)

        val ex = server.takeRequest()
        assertEquals("POST", ex.method)
        assertEquals("/oauth-service/oauth/exchange/user/2.0", ex.path)
        assertEquals("mfa_token=M1", ex.body.readUtf8())
        assertTrue("oauth_token=\"T1\"" in ex.getHeader("Authorization")!!)
        assertFalse("S1" in ex.getHeader("Authorization")!!, "секрет токена не передається")
    }

    @Test
    fun refreshRejectedMeansRelink() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertFailsWith<GarminException.AuthRejected> { api.refreshAccess(tokens(), consumer) }
    }

    @Test
    fun refreshWithChangedFormatIsFormatError() {
        server.enqueue(json(200, """<html>login</html>"""))
        assertFailsWith<GarminException.Format> { api.refreshAccess(tokens(), consumer) }
        server.enqueue(json(200, """{"token":"x"}"""))
        assertFailsWith<GarminException.Format> { api.refreshAccess(tokens(), consumer) }
    }

    @Test
    fun uploadSendsMultipartWithBearer() {
        server.enqueue(json(202, """{"detailedImportResult":{"uploadId":123456,"successes":[],"failures":[]}}"""))
        val r = api.upload(tokens(), "workout-1.tcx", "<tcx/>".toByteArray())
        assertEquals(UploadResult.Uploaded("123456"), r)
        val req = server.takeRequest()
        assertEquals("/upload-service/upload", req.path)
        assertEquals("Bearer acc1", req.getHeader("Authorization"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        val body = req.body.readUtf8()
        assertTrue("name=\"file\"; filename=\"workout-1.tcx\"" in body && "<tcx/>" in body, body)
    }

    @Test
    fun uploadResultClassification() {
        val dup = """{"detailedImportResult":{"uploadId":"","successes":[],"failures":[{"internalId":1,"messages":[{"code":202,"content":"Duplicate Activity."}]}]}}"""
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(409, dup))
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(409, ""))
        assertEquals(UploadResult.Duplicate, GarminApi.uploadResult(200, dup))
        assertEquals(UploadResult.NeedsRelink, GarminApi.uploadResult(401, ""))
        assertIs<UploadResult.Transient>(GarminApi.uploadResult(503, "<html/>"))
        assertIs<UploadResult.Transient>(GarminApi.uploadResult(429, ""))
        assertIs<UploadResult.Rejected>(GarminApi.uploadResult(400, ""))
        assertIs<UploadResult.Rejected>(GarminApi.uploadResult(202, """{"detailedImportResult":{"failures":[{"messages":[{"code":100,"content":"bad"}]}]}}"""))
        assertIs<UploadResult.Unexpected>(GarminApi.uploadResult(200, "<html>new UI</html>"))
        assertIs<UploadResult.Unexpected>(GarminApi.uploadResult(200, """{"result":"ok"}"""))
        assertEquals(UploadResult.Uploaded(null), GarminApi.uploadResult(201, """{"detailedImportResult":{"failures":[]}}"""))
    }

    @Test
    fun networkFailureIsTransient() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertIs<UploadResult.Transient>(api.upload(tokens(), "w.tcx", ByteArray(1)))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertFailsWith<GarminException.Network> { api.refreshAccess(tokens(), consumer) }
    }

    @Test
    fun profileNameIsOptional() {
        server.enqueue(json(200, """{"displayName":"runner42","userName":"u@x.com"}"""))
        assertEquals("u@x.com", api.profileName(tokens()))
        server.enqueue(json(200, """{"displayName":"runner42","userName":""}"""))
        assertEquals("runner42", api.profileName(tokens()))
        server.enqueue(MockResponse().setResponseCode(500))
        assertNull(api.profileName(tokens()))
    }

    @Test
    fun uploaderRefreshesExpiredTokenFirst() {
        server.enqueue(json(200, """{"access_token":"A2","expires_in":3600}"""))
        server.enqueue(json(200, """{"detailedImportResult":{"uploadId":7,"failures":[]}}"""))
        var stored: GarminTokens? = null
        val r = GarminUploader(api, { consumer }, { now }).upload(tokens(expiresAt = now - 1), "w.tcx", ByteArray(1)) { stored = it }
        assertEquals(UploadResult.Uploaded("7"), r)
        assertEquals("A2", stored?.accessToken)
        server.takeRequest()
        assertEquals("Bearer A2", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun uploaderRetriesOnceAfter401() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(json(200, """{"access_token":"A3","expires_in":3600}"""))
        server.enqueue(MockResponse().setResponseCode(409))
        val r = GarminUploader(api, { consumer }, { now }).upload(tokens(), "w.tcx", ByteArray(1)) {}
        assertEquals(UploadResult.Duplicate, r)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun uploaderReportsRelinkWhenRefreshRejected() {
        server.enqueue(MockResponse().setResponseCode(401))
        val r = GarminUploader(api, { consumer }, { now }).upload(tokens(expiresAt = 0), "w.tcx", ByteArray(1)) {}
        assertEquals(UploadResult.NeedsRelink, r)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun uploaderNeverThrows() {
        val r = GarminUploader(api, { throw IllegalStateException("boom") }, { now }).upload(tokens(expiresAt = 0), "w.tcx", ByteArray(1)) {}
        assertIs<UploadResult.Unexpected>(r)
        val r2 = GarminUploader(api, { throw GarminException.Network("offline") }, { now }).upload(tokens(expiresAt = 0), "w.tcx", ByteArray(1)) {}
        assertIs<UploadResult.Transient>(r2)
    }
}
