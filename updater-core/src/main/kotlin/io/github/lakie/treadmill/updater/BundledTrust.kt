package io.github.lakie.treadmill.updater

import java.io.InputStream
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Довіра для OTA на Android 6 (ADR 0001, Р7.2): системне сховище **плюс** вбудований набір
 * кореневих CA GitHub (`github-roots.pem`). Спершу перевіряє система; якщо вона не знає кореня —
 * вбудований набір. Перевірку імені хоста робить HTTP-клієнт як зазвичай.
 */
public object BundledTrust {
    private const val RESOURCE = "/io/github/lakie/treadmill/updater/github-roots.pem"

    /** Вбудовані корені. */
    public fun bundledCertificates(): List<X509Certificate> =
        requireNotNull(BundledTrust::class.java.getResourceAsStream(RESOURCE)) { "немає $RESOURCE" }.use(::readPem)

    /** Сертифікати з PEM (коментарі між блоками ігноруються). */
    public fun readPem(input: InputStream): List<X509Certificate> {
        val factory = CertificateFactory.getInstance("X.509")
        val text = input.readBytes().toString(Charsets.US_ASCII)
        return PEM_BLOCK.findAll(text).map { m ->
            factory.generateCertificate(m.value.toByteArray(Charsets.US_ASCII).inputStream()) as X509Certificate
        }.toList()
    }

    /** Системний [X509TrustManager] платформи (на Android — AndroidCAStore). */
    public fun systemTrustManager(): X509TrustManager = trustManagerFor(null)

    /** TrustManager лише з [certificates]. */
    public fun trustManagerFor(certificates: Collection<X509Certificate>?): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        if (certificates == null) {
            tmf.init(null as KeyStore?)
        } else {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            certificates.forEachIndexed { i, c -> ks.setCertificateEntry("bundled-$i", c) }
            tmf.init(ks)
        }
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /** Система + вбудовані корені. [primary] = null — лише вбудовані (для тестів). */
    public fun composite(primary: X509TrustManager?, extra: Collection<X509Certificate> = bundledCertificates()): X509TrustManager =
        CompositeTrustManager(primary, trustManagerFor(extra))

    public fun sslContext(trustManager: X509TrustManager): SSLContext =
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }

    private val PEM_BLOCK = Regex("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----")

    private class CompositeTrustManager(
        private val primary: X509TrustManager?,
        private val bundled: X509TrustManager,
    ) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            if (primary != null) {
                try {
                    primary.checkServerTrusted(chain, authType)
                    return
                } catch (systemFailure: CertificateException) {
                    try {
                        bundled.checkServerTrusted(chain, authType)
                        return
                    } catch (_: CertificateException) {
                        throw systemFailure
                    }
                }
            }
            bundled.checkServerTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String): Unit =
            throw CertificateException("клієнтські сертифікати не використовуються")

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            (primary?.acceptedIssuers.orEmpty().toList() + bundled.acceptedIssuers).toTypedArray()
    }
}
