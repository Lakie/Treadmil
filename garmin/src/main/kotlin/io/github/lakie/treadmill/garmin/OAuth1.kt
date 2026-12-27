package io.github.lakie.treadmill.garmin

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl
import okio.ByteString.Companion.toByteString

/** OAuth 1.0a consumer — пара з публічного файлу (див. [ConsumerSource]), у репозиторії її немає. */
public class OAuthConsumer(public val key: String, public val secret: String) {
    override fun toString(): String = "OAuthConsumer(***)"
}

/**
 * Підпис OAuth 1.0a HMAC-SHA1 (RFC 5849, розділ 3.4) — власна реалізація.
 * Base64 — через okio (`java.util.Base64` на API 23 немає).
 */
public object OAuth1 {
    private val random = SecureRandom()

    /** Відсоткове кодування RFC 3986 (розділ 3.6 RFC 5849): лише `A–Z a–z 0–9 - . _ ~` без змін. */
    public fun encode(value: String): String {
        val out = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                out.append(ch)
            } else {
                out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
        }
        return out.toString()
    }

    /**
     * @param baseUrl URL без запиту й фрагмента (`https://host/path`).
     * @param params усі параметри: із запиту, з тіла `x-www-form-urlencoded` і `oauth_*` (без `oauth_signature`).
     */
    public fun signature(method: String, baseUrl: String, params: List<Pair<String, String>>, consumerSecret: String, tokenSecret: String?): String {
        val normalized = params.map { encode(it.first) to encode(it.second) }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${it.first}=${it.second}" }
        val base = method.uppercase() + "&" + encode(baseUrl) + "&" + encode(normalized)
        val key = encode(consumerSecret) + "&" + encode(tokenSecret.orEmpty())
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        return mac.doFinal(base.toByteArray(Charsets.UTF_8)).toByteString().base64()
    }

    /** Заголовок `Authorization: OAuth …` для запиту [url] з тілом [formParams]. */
    public fun authorizationHeader(
        method: String,
        url: HttpUrl,
        formParams: List<Pair<String, String>>,
        consumer: OAuthConsumer,
        token: String?,
        tokenSecret: String?,
        timestampSeconds: Long = System.currentTimeMillis() / 1000,
        nonce: String = nonce(),
    ): String {
        val oauth = buildList {
            add("oauth_consumer_key" to consumer.key)
            add("oauth_nonce" to nonce)
            add("oauth_signature_method" to "HMAC-SHA1")
            add("oauth_timestamp" to timestampSeconds.toString())
            if (token != null) add("oauth_token" to token)
            add("oauth_version" to "1.0")
        }
        val query = (0 until url.querySize).map { url.queryParameterName(it) to (url.queryParameterValue(it) ?: "") }
        val base = url.newBuilder().query(null).fragment(null).build().toString()
        val sig = signature(method, base, query + formParams + oauth, consumer.secret, tokenSecret)
        return "OAuth " + (oauth + ("oauth_signature" to sig)).joinToString(", ") { "${encode(it.first)}=\"${encode(it.second)}\"" }
    }

    private fun nonce(): String = ByteArray(16).also(random::nextBytes).toByteString().hex()

    private val HEX = "0123456789ABCDEF".toCharArray()
}
