package io.github.lakie.treadmill.updater

import java.io.InputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Перевірка підпису маніфесту (ECDSA P-256, `SHA256withECDSA`, DER-підпис від `openssl dgst -sign`)
 * і SHA-256 активів (ADR 0001, Р7.3). Усе є в API 23 без бібліотек.
 */
public class ManifestVerifier private constructor(private val key: PublicKey) {

    /** Підпис валідний — повертає розібраний маніфест; ні — [ManifestException]. */
    public fun verifyAndParse(manifestBytes: ByteArray, signature: ByteArray): UpdateManifest {
        if (!verify(manifestBytes, signature)) throw ManifestException("підпис маніфесту невалідний")
        return UpdateManifest.parse(manifestBytes)
    }

    public fun verify(manifestBytes: ByteArray, signature: ByteArray): Boolean = try {
        Signature.getInstance(ALGORITHM).run {
            initVerify(key)
            update(manifestBytes)
            verify(signature)
        }
    } catch (_: java.security.SignatureException) {
        false // зіпсований DER
    }

    public companion object {
        public const val ALGORITHM: String = "SHA256withECDSA"

        /**
         * Ключ із конфігурації збірки (`OTA_MANIFEST_PUBKEY`: base64 DER SubjectPublicKeyInfo).
         * Порожній рядок означає «OTA вимкнено» — повертає `null`. Будь-який некоректний ключ
         * (не base64, не SubjectPublicKeyInfo, не EC P-256) — [IllegalArgumentException];
         * агент трактує її теж як «OTA вимкнено».
         */
        public fun fromBase64(publicKeyBase64: String): ManifestVerifier? {
            val trimmed = publicKeyBase64.trim()
            if (trimmed.isEmpty()) return null
            val key = try {
                KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64Codec.decode(trimmed)))
            } catch (e: java.security.GeneralSecurityException) {
                throw IllegalArgumentException("некоректний ключ маніфесту: ${e.javaClass.simpleName}", e)
            } catch (e: RuntimeException) {
                throw IllegalArgumentException("некоректний ключ маніфесту: ${e.javaClass.simpleName}", e)
            }
            val bits = (key as? java.security.interfaces.ECPublicKey)?.params?.order?.bitLength()
            require(bits == P256_ORDER_BITS) { "очікується ключ EC P-256" }
            return ManifestVerifier(key)
        }

        private const val P256_ORDER_BITS = 256

        /** SHA-256 потоку малими hex. */
        public fun sha256Hex(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Чи збігається файл з активом маніфесту (розмір і SHA-256). */
        public fun matches(asset: ManifestAsset, size: Long, input: InputStream): Boolean =
            size == asset.size && sha256Hex(input) == asset.sha256
    }
}

/** Base64 без `java.util.Base64` (його немає на API 23) і без `android.util.Base64` (немає на JVM). */
internal object Base64Codec {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun decode(text: String): ByteArray {
        val clean = text.filterNot { it.isWhitespace() }.trimEnd('=')
        require(clean.all { it in ALPHABET }) { "не base64" }
        require(clean.length % 4 != 1) { "не base64: довжина" }
        val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
        var acc = 0
        var bits = 0
        for (c in clean) {
            acc = (acc shl 6) or ALPHABET.indexOf(c)
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
