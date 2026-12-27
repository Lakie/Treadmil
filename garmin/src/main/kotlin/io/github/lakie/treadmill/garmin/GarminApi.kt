package io.github.lakie.treadmill.garmin

import java.io.IOException
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Адреси Garmin. Усе неофіційне: Garmin може змінити будь-що (docs/dev/garmin.md). Базові URL
 * змінні лише для тестів (MockWebServer).
 */
public class GarminConfig(
    public val sso: String = "https://sso.garmin.com",
    public val connectApi: String = "https://connectapi.garmin.com",
    /** Публічний файл з OAuth consumer (той самий, що бере garth); завантажуємо під час роботи. */
    public val consumerUrl: String = "https://thegarth.s3.amazonaws.com/oauth_consumer.json",
    /** User-Agent мобільного застосунку Garmin Connect — consumer видано для нього. */
    public val userAgent: String = "com.garmin.android.apps.connectmobile",
) {
    /** CAS-сервіс, для якого SSO видає квиток; той самий URL іде в `login-url`. */
    public val service: String get() = "$sso/sso/embed"

    /** Сторінка входу Garmin для WebView: людина вводить email, пароль і код MFA на сторінці Garmin. */
    public fun signInUrl(): String = "$sso/sso/signin".toHttpUrl().newBuilder()
        .addQueryParameter("id", "gauth-widget")
        .addQueryParameter("embedWidget", "true")
        .addQueryParameter("gauthHost", service)
        .addQueryParameter("service", service)
        .addQueryParameter("source", service)
        .addQueryParameter("redirectAfterAccountLoginUrl", service)
        .addQueryParameter("redirectAfterAccountCreationUrl", service)
        .build().toString()

    /** Хост SSO: лише на ньому шукаємо квиток у сторінці. */
    public val ssoHost: String get() = sso.toHttpUrl().host

    /** Куди WebView входу може переходити (верхній рівень): SSO і Connect, HTTPS лише на порту SSO (443). */
    public fun loginHostAllowed(url: String): Boolean {
        val u = url.toHttpUrlOrNullSafe() ?: return false
        val s = sso.toHttpUrl()
        return u.scheme == s.scheme && u.port == s.port && (u.host == s.host || u.host == CONNECT_HOST)
    }

    /** Квиток `ST-…` з адреси, на яку SSO перенаправляє після входу; null — це ще не вона. */
    public fun ticketFrom(url: String): String? {
        val u = url.toHttpUrlOrNullSafe() ?: return null
        val s = service.toHttpUrl()
        if (u.scheme != s.scheme || u.host != s.host || u.port != s.port || u.encodedPath != s.encodedPath) return null
        return u.queryParameter("ticket")?.takeIf { TICKET.matches(it) }
    }

    private fun String.toHttpUrlOrNullSafe(): HttpUrl? = try {
        toHttpUrl()
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        val TICKET = Regex("ST-[A-Za-z0-9._-]{1,512}")
        const val CONNECT_HOST = "connect.garmin.com"
    }
}

/** Помилки обміну з Garmin, без жодного секрету в повідомленні. */
public sealed class GarminException(message: String) : Exception(message) {
    /** Мережа: тимчасово, повторити пізніше. */
    public class Network(message: String) : GarminException(message)

    /** OAuth1 не приймають (протермінований чи відкликаний): потрібен новий вхід. */
    public class AuthRejected(message: String) : GarminException(message)

    /** Код HTTP, відмінний від 2xx; 408/429/5xx — [transient]. */
    public class Http(public val code: Int, message: String) : GarminException(message) {
        public val transient: Boolean get() = code == 408 || code == 429 || code >= 500
    }

    /** Відповідь не того формату — Garmin щось змінив. */
    public class Format(message: String) : GarminException(message)
}

/** Результат вивантаження одного тренування. */
public sealed class UploadResult {
    public data class Uploaded(val uploadId: String?) : UploadResult()

    /** Garmin вже має це тренування — для нас це успіх. */
    public object Duplicate : UploadResult()

    /** Потрібно під'єднати Garmin знову (OAuth1 не оновлює OAuth2). */
    public object NeedsRelink : UploadResult()

    /** Мережа, 5xx, 429: повторити з паузою, людині не повідомляти. */
    public data class Transient(val reason: String) : UploadResult()

    /** Garmin явно відхилив файл (400/422 або `failures`) — повтор того самого файлу не допоможе. */
    public data class Rejected(val reason: String) : UploadResult()

    /**
     * Неочікувана відповідь (інший код, як-от 403/404, чи формат) — можливо, Garmin змінив API або
     * тимчасово блокує. Повтор з паузою, людині — сповіщення.
     */
    public data class Unexpected(val reason: String) : UploadResult()
}

/**
 * HTTP-частина: consumer, обмін квитка на токени, оновлення OAuth2, профіль, вивантаження.
 * Кожен виклик — синхронний (не з головного потоку), кожен збій — [GarminException], без падінь.
 *
 * @param http клієнт з таймаутами й довірою до сертифікатів (у :app — вбудовані корені, як для OTA).
 */
public class GarminApi(http: OkHttpClient, private val config: GarminConfig = GarminConfig(), private val clock: () -> Long = System::currentTimeMillis) {
    /**
     * Без власних повторів OkHttp (`retryOnConnectionFailure`): на 408 чи обірване з'єднання він
     * сам надіслав би запит удруге — файл тренування двічі, одноразовий квиток SSO двічі. Повтори —
     * лише черга, з паузою.
     */
    private val http: OkHttpClient = http.newBuilder().retryOnConnectionFailure(false).build()

    @Volatile
    private var consumer: OAuthConsumer? = null

    /**
     * Consumer: спершу пам'ять і збережена копія ([consumerCache]), мережа — лише коли копії немає
     * або [refresh] (Garmin відхилив ключ). Публічний файл контролює третя сторона, тож без потреби
     * його не смикаємо. Завантажений з мережі consumer **не** запам'ятовується: це робить
     * [adoptConsumer] лише після успішного обміну квитка чи оновлення токена.
     */
    public fun consumer(consumerCache: ConsumerCache? = null, refresh: Boolean = false): OAuthConsumer {
        if (!refresh) {
            consumer?.let { return it }
            consumerCache?.load()?.let {
                consumer = it
                return it
            }
        }
        val loaded = try {
            val text = call(Request.Builder().url(config.consumerUrl).build()) { it.bodyText() }
            val m = MiniJson.parseObject(text)
            OAuthConsumer(
                m.str("consumer_key")?.takeIf { it.isNotBlank() } ?: throw GarminException.Format("немає consumer_key"),
                m.str("consumer_secret")?.takeIf { it.isNotBlank() } ?: throw GarminException.Format("немає consumer_secret"),
            )
        } catch (e: JsonException) {
            throw GarminException.Format("consumer: ${e.message}")
        }
        return loaded
    }

    /** Consumer спрацював (обмін чи оновлення вдались) — у пам'ять і в копію, якщо він новий. */
    public fun adoptConsumer(c: OAuthConsumer, consumerCache: ConsumerCache? = null) {
        val cur = consumer
        if (cur != null && cur.key == c.key && cur.secret == c.secret) return
        consumer = c
        consumerCache?.save(c)
    }

    /** Квиток SSO → токени (без акаунта: його дає [account]). */
    public fun exchangeTicket(ticket: String, consumer: OAuthConsumer): GarminTokens {
        val url = "${config.connectApi}/oauth-service/oauth/preauthorized".toHttpUrl().newBuilder()
            .addQueryParameter("ticket", ticket)
            .addQueryParameter("login-url", config.service)
            .addQueryParameter("accepts-mfa-tokens", "true")
            .build()
        val req = Request.Builder().url(url)
            .header("User-Agent", config.userAgent)
            .header("Authorization", OAuth1.authorizationHeader("GET", url, emptyList(), consumer, null, null))
            .build()
        val form = call(req) { GarminText.parseForm(it.bodyText()).toMap() }
        val token = form["oauth_token"]?.takeIf { it.isNotEmpty() } ?: throw GarminException.Format("немає oauth_token")
        val secret = form["oauth_token_secret"]?.takeIf { it.isNotEmpty() } ?: throw GarminException.Format("немає oauth_token_secret")
        val now = clock()
        val partial = GarminTokens(token, secret, form["mfa_token"]?.takeIf { it.isNotEmpty() }, "", 0, now, "")
        return refreshAccess(partial, consumer)
    }

    /** Новий OAuth2 за OAuth1 (`exchange/user/2.0`). 401/403 — [GarminException.AuthRejected]. */
    public fun refreshAccess(tokens: GarminTokens, consumer: OAuthConsumer): GarminTokens {
        val url = "${config.connectApi}/oauth-service/oauth/exchange/user/2.0".toHttpUrl()
        val form = buildList { tokens.mfaToken?.let { add("mfa_token" to it) } }
        val body = FormBody.Builder().apply { form.forEach { add(it.first, it.second) } }.build()
        val req = Request.Builder().url(url).post(body)
            .header("User-Agent", config.userAgent)
            .header("Authorization", OAuth1.authorizationHeader("POST", url, form, consumer, tokens.oauth1Token, tokens.oauth1Secret))
            .build()
        val json = try {
            call(req) { MiniJson.parseObject(it.bodyText()) }
        } catch (e: GarminException.Http) {
            if (e.code == 401 || e.code == 403) throw GarminException.AuthRejected("OAuth1 не прийнято (${e.code})")
            throw e
        } catch (e: JsonException) {
            throw GarminException.Format("exchange: ${e.message}")
        }
        val access = json.str("access_token")?.takeIf { it.isNotEmpty() } ?: throw GarminException.Format("немає access_token")
        val expiresIn = json.long("expires_in")?.takeIf { it > 0 } ?: throw GarminException.Format("немає expires_in")
        // Величезне значення (1e300, Long.MAX) не має переповнити строк у минуле (BUG-27):
        // OAuth2 Garmin живе години, тож більше за рік — обрізаємо.
        return tokens.withAccess(access, clock() + expiresIn.coerceAtMost(MAX_EXPIRES_IN_S) * 1000)
    }

    /**
     * Акаунт: ім'я для показу (після маскування) — `userName` (зазвичай email), інакше `fullName`
     * чи `displayName`; стабільний id — хеш `profileId` (або `userName`). null — профіль не прочитано.
     */
    public fun account(tokens: GarminTokens): GarminAccount? = try {
        val req = Request.Builder().url("${config.connectApi}/userprofile-service/socialProfile")
            .header("User-Agent", config.userAgent)
            .header("Authorization", "Bearer ${tokens.accessToken}")
            .build()
        val json = call(req) { MiniJson.parseObject(it.bodyText()) }
        val name = listOf("userName", "fullName", "displayName").firstNotNullOfOrNull { k -> json.str(k)?.takeIf { it.isNotBlank() } }
        val stable = json.long("profileId")?.let { "pid:$it" }
            ?: json.str("userName")?.takeIf { it.isNotBlank() }?.let { "user:" + it.lowercase() }
        GarminAccount(name, stable?.let(GarminText::hash))
    } catch (_: GarminException) {
        null
    } catch (_: JsonException) {
        null
    }

    /**
     * Вивантажити файл (`upload-service`). Токен має бути свіжим — це робить [GarminUploader].
     * 409 або повідомлення «Duplicate» — [UploadResult.Duplicate].
     */
    public fun upload(tokens: GarminTokens, fileName: String, content: ByteArray): UploadResult {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, content.toRequestBody(OCTET))
            .build()
        val req = Request.Builder().url("${config.connectApi}/upload-service/upload").post(body)
            .header("User-Agent", config.userAgent)
            .header("Authorization", "Bearer ${tokens.accessToken}")
            .build()
        return try {
            http.newCall(req).execute().use { r -> uploadResult(r.code, r.bodyText()) }
        } catch (e: IOException) {
            UploadResult.Transient("мережа: ${e.javaClass.simpleName}")
        }
    }

    private fun <T> call(req: Request, read: (Response) -> T): T = try {
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw GarminException.Http(r.code, "HTTP ${r.code}")
            read(r)
        }
    } catch (e: IOException) {
        throw GarminException.Network("мережа: ${e.javaClass.simpleName}")
    }

    public companion object {
        private val OCTET = "application/octet-stream".toMediaType()
        private const val MAX_BODY = 256 * 1024L
        private const val MAX_EXPIRES_IN_S = 365L * 24 * 3600

        private fun Response.bodyText(): String {
            val b = body ?: return ""
            val len = b.contentLength()
            if (len > MAX_BODY) throw GarminException.Format("завелика відповідь")
            return b.source().let { src ->
                src.request(MAX_BODY + 1)
                if (src.buffer.size > MAX_BODY) throw GarminException.Format("завелика відповідь")
                src.buffer.readUtf8()
            }
        }

        /** Відповідь upload-service → результат. Тестується окремо від мережі. */
        public fun uploadResult(code: Int, text: String): UploadResult {
            val json = try {
                if (text.isBlank()) null else MiniJson.parseObject(text)
            } catch (_: JsonException) {
                null
            }
            val result = json?.get("detailedImportResult") as? Map<*, *>
            val rawFailures = result?.get("failures")
            val failures = (rawFailures as? List<*>).orEmpty()
            val duplicate = code == 409 || failures.any { f ->
                ((f as? Map<*, *>)?.get("messages") as? List<*>).orEmpty().any { m ->
                    val msg = m as? Map<*, *>
                    (msg?.get("code") as? Double)?.toInt() == DUPLICATE_CODE || (msg?.get("content") as? String)?.contains("duplicate", ignoreCase = true) == true
                }
            }
            return when {
                duplicate -> UploadResult.Duplicate
                code == 401 -> UploadResult.NeedsRelink
                code == 408 || code == 429 || code >= 500 -> UploadResult.Transient("HTTP $code")
                code == 400 || code == 422 -> UploadResult.Rejected("HTTP $code")
                code !in 200..299 -> UploadResult.Unexpected("HTTP $code")
                result == null -> UploadResult.Unexpected("немає detailedImportResult")
                // Не масив — Garmin змінив формат; не вважаємо це успіхом (BUG-26).
                rawFailures != null && rawFailures !is List<*> -> UploadResult.Unexpected("failures не масив")
                failures.isNotEmpty() -> UploadResult.Rejected("Garmin відхилив файл")
                else -> UploadResult.Uploaded(
                    (result["uploadId"] as? Double)?.toLong()?.toString() ?: (result["uploadUuid"] as? Map<*, *>)?.get("uuid") as? String,
                )
            }
        }

        /** Код Garmin «Duplicate Activity» у `failures[].messages[].code`. */
        private const val DUPLICATE_CODE = 202
    }
}

/** Акаунт Garmin: [name] — лише для маскування й показу; [id] — хеш стабільного id, порівнювати акаунти. */
public data class GarminAccount(val name: String?, val id: String?) {
    override fun toString(): String = "GarminAccount(***)"
}

/** Копія consumer у приватному сховищі :app: якщо публічний файл зникне, вхід і оновлення ще працюють. */
public interface ConsumerCache {
    public fun load(): OAuthConsumer?
    public fun save(consumer: OAuthConsumer)
}
