package io.github.lakie.treadmill.updater

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Фікстура в resources згенерована так само, як у CI: `make_manifest.py` + `openssl dgst -sha256 -sign`
 * одноразовим ключем P-256 (приватну частину не збережено; `pub.b64` — лише публічний ключ).
 */
class ManifestVerifierTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.classLoader.getResourceAsStream(name)) { "немає $name" }.use { it.readBytes() }

    private val manifestBytes = resource("manifest.json")
    private val signature = resource("manifest.json.sig")
    private val verifier = requireNotNull(ManifestVerifier.fromBase64(String(resource("pub.b64"))))

    @Test
    fun `openssl-signed manifest from make_manifest_py verifies and parses`() {
        val m = verifier.verifyAndParse(manifestBytes, signature)
        assertEquals(1042, m.versionCode)
        assertEquals("dev", m.channel)
        assertEquals("dev-main", m.tag)
        assertEquals("тест", m.notes)
        val app = requireNotNull(m.asset("app"))
        assertEquals("io.github.lakie.treadmill", app.packageName)
        val apk = resource("treadmill-app.apk")
        assertTrue(ManifestVerifier.matches(app, apk.size.toLong(), apk.inputStream()))
        assertFalse(ManifestVerifier.matches(app, apk.size.toLong(), (apk + 0).inputStream()))
    }

    @Test
    fun `one changed byte or a foreign key breaks the signature`() {
        val tampered = manifestBytes.copyOf().also { it[it.indexOf('1'.code.toByte())] = '9'.code.toByte() }
        assertFalse(verifier.verify(tampered, signature))
        assertFailsWith<ManifestException> { verifier.verifyAndParse(tampered, signature) }
        assertFalse(verifier.verify(manifestBytes, signature.copyOf(signature.size - 1)))
        assertFalse(verifier.verify(manifestBytes, byteArrayOf(1, 2, 3)))

        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val otherSig = Signature.getInstance("SHA256withECDSA").run {
            initSign(other.private)
            update(manifestBytes)
            sign()
        }
        assertFalse(verifier.verify(manifestBytes, otherSig))
    }

    @Test
    fun `empty key means OTA disabled, wrong curve is refused`() {
        assertNull(ManifestVerifier.fromBase64(""))
        assertNull(ManifestVerifier.fromBase64("  "))
        val p384 = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val b64 = java.util.Base64.getEncoder().encodeToString(p384.public.encoded)
        assertFailsWith<IllegalArgumentException> { ManifestVerifier.fromBase64(b64) }
    }

    @Test
    fun `base64 codec matches the JDK`() {
        val r = java.util.Random(1)
        repeat(200) { n ->
            val bytes = ByteArray(n).also(r::nextBytes)
            val text = java.util.Base64.getEncoder().encodeToString(bytes)
            assertEquals(bytes.toList(), Base64Codec.decode(text).toList())
            assertEquals(bytes.toList(), Base64Codec.decode(text.chunked(10).joinToString("\n")).toList())
        }
        assertFailsWith<IllegalArgumentException> { Base64Codec.decode("ab*c") }
    }
}
