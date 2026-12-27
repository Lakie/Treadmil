package io.github.lakie.treadmill.app.garmin

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import io.github.lakie.treadmill.garmin.ConsumerCache
import io.github.lakie.treadmill.garmin.GarminTokens
import io.github.lakie.treadmill.garmin.OAuthConsumer
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Токени Garmin на профіль: AES-256/GCM, ключ в Android Keystore (API 23, не експортується),
 * шифротекст — у приватних prefs `garmin_tokens`. Пароль сюди не потрапляє ніколи: його бачить
 * лише сторінка Garmin у WebView.
 *
 * Якщо Keystore зламаний (буває на прошивках з root), токени не зберігаються взагалі — без
 * відкритого запасного варіанту; людина побачить помилку під'єднання.
 *
 * Обмеження (known-debt): root на планшеті може дістати і ключ (через keystore-демон), і шифротекст.
 */
class TokenVault(context: Context) : ConsumerCache {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(profileId: Long): GarminTokens? = decrypt(prefs.getString(key(profileId), null))?.let(GarminTokens::deserialize)

    /** @return false — Keystore недоступний, токени не збережено. */
    fun save(profileId: Long, tokens: GarminTokens): Boolean {
        val enc = encrypt(tokens.serialize()) ?: return false
        return prefs.edit().putString(key(profileId), enc).commit()
    }

    fun delete(profileId: Long) {
        prefs.edit().remove(key(profileId)).commit()
    }

    fun linkedProfiles(): Set<Long> = prefs.all.keys.mapNotNull { k -> k.removePrefix(TOKEN_PREFIX).takeIf { k.startsWith(TOKEN_PREFIX) }?.toLongOrNull() }.toSet()

    /** Копія публічного consumer: якщо файл garth зникне, вхід і оновлення ще працюватимуть. */
    override fun load(): OAuthConsumer? = decrypt(prefs.getString(CONSUMER, null))?.let { s ->
        val i = s.indexOf('\n')
        if (i <= 0) null else OAuthConsumer(s.substring(0, i), s.substring(i + 1))
    }

    override fun save(consumer: OAuthConsumer) {
        encrypt(consumer.key + "\n" + consumer.secret)?.let { prefs.edit().putString(CONSUMER, it).apply() }
    }

    private fun key(profileId: Long) = TOKEN_PREFIX + profileId

    private fun encrypt(plain: String): String? = try {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        b64(c.iv) + ":" + b64(ct)
    } catch (e: GeneralSecurityException) {
        Log.w(TAG, "шифрування: ${e.javaClass.simpleName}")
        null
    } catch (e: RuntimeException) {
        Log.w(TAG, "шифрування: ${e.javaClass.simpleName}")
        null
    }

    private fun decrypt(stored: String?): String? {
        if (stored == null) return null
        val i = stored.indexOf(':')
        if (i <= 0) return null
        return try {
            val c = Cipher.getInstance(TRANSFORMATION)
            c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(stored.substring(0, i), Base64.NO_WRAP)))
            String(c.doFinal(Base64.decode(stored.substring(i + 1), Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "розшифрування: ${e.javaClass.simpleName}")
            null
        } catch (e: RuntimeException) {
            Log.w(TAG, "розшифрування: ${e.javaClass.simpleName}")
            null
        }
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    private companion object {
        const val TAG = "Garmin"
        const val PREFS = "garmin_tokens"
        const val TOKEN_PREFIX = "tokens."
        const val CONSUMER = "consumer"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "garmin.tokens.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
