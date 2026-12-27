package io.github.lakie.treadmill.garmin

import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OAuthAndTextTest {
    /** Відомий приклад підпису OAuth 1.0a з документації Twitter (перераховано незалежно). */
    @Test
    fun hmacSha1SignatureMatchesKnownVector() {
        val params = listOf(
            "include_entities" to "true",
            "status" to "Hello Ladies + Gentlemen, a signed OAuth request!",
            "oauth_consumer_key" to "xvz1evFS4wEEPTGEFPHBog",
            "oauth_nonce" to "kYjzVBB8Y0ZFabxSWbWovY3uYSQ2pTgmZeNu2VS4cg",
            "oauth_signature_method" to "HMAC-SHA1",
            "oauth_timestamp" to "1318622958",
            "oauth_token" to "370773112-GmHxMAgYyLbNEtIKZeRNFsMKPR9EyMZeS9weJAEb",
            "oauth_version" to "1.0",
        )
        assertEquals(
            "hCtSmYh+iHYCEqBWrE7C7hYmtUk=",
            OAuth1.signature("POST", "https://api.twitter.com/1.1/statuses/update.json", params, "kAcSOqF21Fu85e7zjz7ZN2U4ZRhfV3WpwPAoE3Z7kBw", "LswwdoUaIvS8ltyTt5jkRh4J50vUPVVHtR2YPi5kE"),
        )
    }

    @Test
    fun headerUsesQueryAndFormParams() {
        val url = "https://api.twitter.com/1.1/statuses/update.json?include_entities=true".toHttpUrl()
        val h = OAuth1.authorizationHeader(
            "POST", url, listOf("status" to "Hello Ladies + Gentlemen, a signed OAuth request!"),
            OAuthConsumer("xvz1evFS4wEEPTGEFPHBog", "kAcSOqF21Fu85e7zjz7ZN2U4ZRhfV3WpwPAoE3Z7kBw"),
            "370773112-GmHxMAgYyLbNEtIKZeRNFsMKPR9EyMZeS9weJAEb", "LswwdoUaIvS8ltyTt5jkRh4J50vUPVVHtR2YPi5kE",
            timestampSeconds = 1318622958, nonce = "kYjzVBB8Y0ZFabxSWbWovY3uYSQ2pTgmZeNu2VS4cg",
        )
        assertTrue(h.startsWith("OAuth "))
        assertTrue("oauth_signature=\"hCtSmYh%2BiHYCEqBWrE7C7hYmtUk%3D\"" in h, h)
        assertFalse("kAcSOq" in h, "секрет consumer не в заголовку")
    }

    @Test
    fun percentEncodingRfc3986() {
        assertEquals("a-._~Z9", OAuth1.encode("a-._~Z9"))
        assertEquals("%20%2B%2A%2F%3D%26", OAuth1.encode(" +*/=&"))
        assertEquals("%D0%86", OAuth1.encode("І"))
    }

    @Test
    fun json() {
        val m = MiniJson.parseObject("""{"a":[1,2.5,-3e2],"b":{"c":null,"d":true},"e":"x\"\u0456\n"}""")
        assertEquals(listOf(1.0, 2.5, -300.0), m["a"])
        assertEquals(mapOf("c" to null, "d" to true), m["b"])
        assertEquals("x\"і\n", m["e"])
        for (bad in listOf("", "{", "[1,]", "{\"a\" 1}", "tru", "\"x", "{} x", "[".repeat(100) + "]".repeat(100))) {
            assertFailsWith<JsonException>(bad) { MiniJson.parse(bad) }
        }
        assertFailsWith<JsonException> { MiniJson.parseObject("[1]") }
        MiniJson.parse("[".repeat(64) + "]".repeat(64))
        assertFailsWith<JsonException>("65 рівнів") { MiniJson.parse("[".repeat(65) + "]".repeat(65)) }
        for (bad in listOf("\"\\u+1F0\"", "\"\\u-001\"", "\"\\u 12A\"")) assertFailsWith<JsonException>(bad) { MiniJson.parse(bad) }
        assertEquals("\u00AF", MiniJson.parse("\"\\u00aF\""))
    }

    @Test
    fun signInUrlAndTicket() {
        val c = GarminConfig()
        val u = c.signInUrl().toHttpUrl()
        assertEquals("sso.garmin.com", u.host)
        assertEquals("/sso/signin", u.encodedPath)
        assertEquals("https://sso.garmin.com/sso/embed", u.queryParameter("service"))
        assertEquals("ST-123-abc.def", c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=ST-123-abc.def"))
        assertNull(c.ticketFrom("https://evil.example/sso/embed?ticket=ST-1"))
        assertNull(c.ticketFrom("https://sso.garmin.com/sso/other?ticket=ST-1"))
        assertNull(c.ticketFrom("http://sso.garmin.com/sso/embed?ticket=ST-1"))
        assertNull(c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=XX-1"))
        assertNull(c.ticketFrom("https://sso.garmin.com/sso/embed?ticket=ST-1%22%3E"))
        assertNull(c.ticketFrom("not a url"))
        assertEquals("sso.garmin.com", c.ssoHost)
        assertTrue(c.loginHostAllowed("https://sso.garmin.com/sso/signin?x=1"))
        assertTrue(c.loginHostAllowed("https://connect.garmin.com/modern/"))
        assertFalse(c.loginHostAllowed("https://www.garmin.com/"))
        assertFalse(c.loginHostAllowed("http://sso.garmin.com/"))
        assertFalse(c.loginHostAllowed("https://sso.garmin.com.evil.example/"))
        assertTrue(c.loginHostAllowed("https://sso.garmin.com:443/sso/signin"))
        assertFalse(c.loginHostAllowed("https://sso.garmin.com:8443/"))
        assertFalse(c.loginHostAllowed("https://connect.garmin.com:444/"))
    }

    @Test
    fun tokensRoundTripAndNeverPrintSecrets() {
        val t = GarminTokens("tok&=1", "sec ret", null, "acc", 1000, 5, "a•••@x.com")
        val back = GarminTokens.deserialize(t.serialize())!!
        assertEquals(listOf("tok&=1", "sec ret", null, "acc", 1000L, 5L, "a•••@x.com"), listOf(back.oauth1Token, back.oauth1Secret, back.mfaToken, back.accessToken, back.accessExpiresAt, back.linkedAt, back.accountLabel))
        for (secret in listOf("tok&=1", "sec ret")) assertFalse(secret in t.toString(), t.toString())
        assertNull(back.accountId)
        val withId = GarminTokens("a", "b", null, "c", 1, 1, "x", "id1")
        assertEquals("id1", GarminTokens.deserialize(withId.serialize())!!.accountId)
        assertTrue(withId.sameAccountAs(t), "id невідомий — той самий")
        assertTrue(withId.sameAccountAs(GarminTokens("a", "b", null, "c", 1, 1, "y", "id1")))
        assertFalse(withId.sameAccountAs(GarminTokens("a", "b", null, "c", 1, 1, "x", "id2")), "маска та сама, id інший")
        assertNull(GarminTokens.deserialize("v=2&o1=a"))
        assertNull(GarminTokens.deserialize("garbage"))
        assertTrue(t.accessExpired(1000))
        assertTrue(t.accessExpired(0), "запас хвилина до кінця")
        val fresh = t.withAccess("a2", 1_000_000)
        assertFalse(fresh.accessExpired(1_000_000 - 61_000))
        assertTrue(fresh.accessExpired(1_000_000 - 59_000))
    }

    @Test
    fun accountIsMasked() {
        assertEquals("i•••@gmail.com", GarminText.maskAccount("ivan.petrenko@gmail.com"))
        assertEquals("I•••o", GarminText.maskAccount("Ivan_Petrenko"))
        assertEquals("a•", GarminText.maskAccount("ab"))
        assertEquals("акаунт Garmin", GarminText.maskAccount(null))
    }
}
