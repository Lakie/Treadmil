package io.github.lakie.treadmill.updater

import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BundledTrustTest {
    private fun pem(name: String): X509Certificate =
        BundledTrust.readPem(requireNotNull(javaClass.getResourceAsStream("/tls/$name"))).single()

    @Test
    fun `bundled roots load and are valid CA certificates for years ahead`() {
        val roots = BundledTrust.bundledCertificates()
        assertEquals(10, roots.size)
        val inFiveYears = java.util.Date(System.currentTimeMillis() + 5L * 365 * 24 * 3600 * 1000)
        roots.forEach {
            assertTrue(it.basicConstraints >= 0, "не CA: ${it.subjectX500Principal}")
            it.checkValidity(inFiveYears)
            it.verify(it.publicKey) // самопідписаний корінь
        }
        assertTrue(roots.any { "USERTrust ECC" in it.subjectX500Principal.name })
    }

    @Test
    fun `composite accepts a chain to an extra root when the primary rejects it`() {
        val ca = pem("ca.pem")
        val leaf = pem("leaf.pem")
        val primaryEmpty = BundledTrust.trustManagerFor(BundledTrust.bundledCertificates().take(1))
        val composite = BundledTrust.composite(primaryEmpty, listOf(ca))
        composite.checkServerTrusted(arrayOf(leaf, ca), "ECDHE_ECDSA")
        composite.checkServerTrusted(arrayOf(leaf), "ECDHE_ECDSA")
        assertFailsWith<CertificateException> { primaryEmpty.checkServerTrusted(arrayOf(leaf, ca), "ECDHE_ECDSA") }
        assertFailsWith<CertificateException> { composite.checkServerTrusted(arrayOf(pem("other.pem")), "ECDHE_ECDSA") }
        assertEquals(2, composite.acceptedIssuers.size)
        assertFailsWith<CertificateException> { composite.checkClientTrusted(arrayOf(leaf), "ECDHE_ECDSA") }
    }

    @Test
    fun `system plus bundled builds an SSL context`() {
        val tm = BundledTrust.composite(BundledTrust.systemTrustManager())
        assertTrue(tm.acceptedIssuers.size > 10)
        BundledTrust.sslContext(tm)
    }
}
