package io.github.lakie.treadmill.garmin

/**
 * Токени одного профілю. OAuth1 живе приблизно рік і служить лише для отримання нового OAuth2;
 * OAuth2 (кілька годин) — для запитів до Connect. Пароль сюди не потрапляє ніколи.
 *
 * [toString] не показує жодного секрету — токени не можуть потрапити в лог випадково.
 */
public class GarminTokens(
    public val oauth1Token: String,
    public val oauth1Secret: String,
    public val mfaToken: String?,
    public val accessToken: String,
    /** Мілісекунди epoch. */
    public val accessExpiresAt: Long,
    /** Коли прив'язали (мілісекунди epoch) — для оцінки строку OAuth1. */
    public val linkedAt: Long,
    /** Ім'я акаунта Garmin, уже замасковане ([GarminText.maskAccount]). */
    public val accountLabel: String,
    /** Хеш стабільного id акаунта ([GarminAccount.id]); null — невідомий. */
    public val accountId: String? = null,
) {
    public fun accessExpired(now: Long): Boolean = now >= accessExpiresAt - EXPIRY_MARGIN_MS

    /** Орієнтовний кінець OAuth1 (≈ рік від прив'язки; Garmin точної дати не дає). */
    public val oauth1ExpiresAtEstimate: Long get() = linkedAt + OAUTH1_LIFETIME_MS

    public fun withAccess(token: String, expiresAt: Long): GarminTokens =
        GarminTokens(oauth1Token, oauth1Secret, mfaToken, token, expiresAt, linkedAt, accountLabel, accountId)

    /**
     * Той самий акаунт, що й [other]? Якщо id хоч одного невідомий — вважаємо, що той самий
     * (нічого не стираємо).
     */
    public fun sameAccountAs(other: GarminTokens): Boolean = accountId == null || other.accountId == null || accountId == other.accountId

    /** Рядок для шифрованого сховища (`ключ=значення&…`, відсоткове кодування). */
    public fun serialize(): String = listOf(
        "v" to "1",
        "o1" to oauth1Token,
        "o1s" to oauth1Secret,
        "mfa" to (mfaToken ?: ""),
        "at" to accessToken,
        "atx" to accessExpiresAt.toString(),
        "linked" to linkedAt.toString(),
        "acc" to accountLabel,
        "aid" to (accountId ?: ""),
    ).joinToString("&") { OAuth1.encode(it.first) + "=" + OAuth1.encode(it.second) }

    override fun toString(): String = "GarminTokens(account=$accountLabel, accessExpiresAt=$accessExpiresAt, ***)"

    public companion object {
        public const val OAUTH1_LIFETIME_MS: Long = 365L * 24 * 3_600_000
        private const val EXPIRY_MARGIN_MS = 60_000L

        /** null — пошкоджений або невідомий формат (тоді профіль треба під'єднати знову). */
        public fun deserialize(text: String): GarminTokens? {
            val m = GarminText.parseForm(text).toMap()
            if (m["v"] != "1") return null
            return GarminTokens(
                oauth1Token = m["o1"]?.takeIf { it.isNotEmpty() } ?: return null,
                oauth1Secret = m["o1s"]?.takeIf { it.isNotEmpty() } ?: return null,
                mfaToken = m["mfa"]?.takeIf { it.isNotEmpty() },
                accessToken = m["at"] ?: return null,
                accessExpiresAt = m["atx"]?.toLongOrNull() ?: return null,
                linkedAt = m["linked"]?.toLongOrNull() ?: return null,
                accountLabel = m["acc"] ?: "",
                accountId = m["aid"]?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

public object GarminText {
    /** `ключ=значення&…` з відсотковим кодуванням (і `+` як пробіл) → пари. */
    public fun parseForm(text: String): List<Pair<String, String>> = text.trim().split('&').filter { it.isNotEmpty() }.map { part ->
        val i = part.indexOf('=')
        if (i < 0) decode(part) to "" else decode(part.substring(0, i)) to decode(part.substring(i + 1))
    }

    private fun decode(s: String): String = try {
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (_: IllegalArgumentException) {
        s
    }

    /** SHA-256 (hex, 32 символи) — стабільний id без самого email чи номера. */
    public fun hash(s: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * Ім'я акаунта для екрана: email — перша літера і домен (`a•••@gmail.com`), інше — перша й
     * остання літери. Повний email ніде не зберігаємо й не показуємо.
     */
    public fun maskAccount(name: String?): String {
        val n = name?.trim().orEmpty()
        if (n.isEmpty()) return "акаунт Garmin"
        val at = n.indexOf('@')
        if (at > 0) return n.first() + "•••" + n.substring(at)
        if (n.length <= 2) return n.first() + "•"
        return n.first() + "•••" + n.last()
    }
}
