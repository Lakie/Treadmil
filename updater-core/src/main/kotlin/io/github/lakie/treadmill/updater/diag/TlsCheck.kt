package io.github.lakie.treadmill.updater.diag

import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import io.github.lakie.treadmill.updater.BundledTrust

/**
 * Перевірка П8 (ADR 0001, Р7.2): чи платформний TLS-стек планшета (Android 6, сховище CA 2020 р.)
 * з'єднується з GitHub і хостами активів. Лише платформні API — саме вони й перевіряються.
 *
 * Запуск на планшеті без встановлення окремого застосунку (клас лежить у нашому APK):
 * ```
 * adb shell 'CLASSPATH=$(pm path io.github.lakie.treadmill.debug | cut -d: -f2) \
 *   app_process /system/bin io.github.lakie.treadmill.updater.diag.TlsCheck'
 * ```
 * Два проходи: лише системне сховище, потім система + вбудовані корені ([BundledTrust]).
 * Див. `tools/checks/p8-tls.sh`. Виводить лише публічні дані (імена хостів, сертифікати, коди HTTP).
 */
public object TlsCheck {
    public val DEFAULT_HOSTS: List<String> = listOf(
        "https://github.com/",
        "https://objects.githubusercontent.com/",
        "https://release-assets.githubusercontent.com/",
        "https://codeload.github.com/",
    )

    /** Ланцюжки редиректів, як їх проходить `:updater` (прямі URL релізів). */
    public val DEFAULT_REDIRECTS: List<String> = listOf(
        "https://github.com/Lakie/Treadmil/releases/latest/download/manifest.json",
        "https://github.com/Lakie/Treadmil/archive/refs/heads/main.zip",
    )

    /** Кореневі CA, до яких зараз ведуть ланцюжки GitHub (за назвою суб'єкта). */
    private val INTERESTING_ROOTS = listOf("USERTrust", "DigiCert Global Root", "ISRG Root", "Sectigo", "Baltimore")

    @JvmStatic
    public fun main(args: Array<String>) {
        val hosts = if (args.isEmpty()) DEFAULT_HOSTS else args.toList()
        val redirects = if (args.isEmpty()) DEFAULT_REDIRECTS else emptyList()
        println("--- 1. Лише системне сховище CA ---")
        val platformOk = run(hosts, redirects) { println(it) }
        println("--- 2. Системне + вбудовані корені :updater (BundledTrust) ---")
        val tm = BundledTrust.composite(BundledTrust.systemTrustManager())
        HttpsURLConnection.setDefaultSSLSocketFactory(BundledTrust.sslContext(tm).socketFactory)
        val bundledOk = run(hosts, redirects) { println(it) }
        println("== ПІДСУМОК П8: система ${if (platformOk) "OK" else "НЕ OK"}; система+вбудовані ${if (bundledOk) "OK" else "НЕ OK"} ==")
        System.exit(if (bundledOk) 0 else 1)
    }

    public fun run(hosts: List<String>, redirects: List<String>, log: (String) -> Unit): Boolean {
        log("== П8: TLS ==")
        log("java.vendor=${System.getProperty("java.vendor")} java.vm.version=${System.getProperty("java.vm.version")}")
        try {
            val params = SSLContext.getDefault().supportedSSLParameters
            log("протоколи: ${params.protocols.joinToString()}")
            log("шифри (з GCM/ECDHE): ${params.cipherSuites.filter { "GCM" in it || "ECDHE" in it || "CHACHA" in it }.take(12).joinToString()}")
        } catch (e: Exception) {
            log("SSLContext: ${e.javaClass.name}: ${e.message}")
        }
        logRoots(log)
        var ok = true
        for (url in hosts) ok = connect(url, followRedirects = false, log = log) && ok
        for (url in redirects) ok = follow(url, log) && ok
        log(if (ok) "== РЕЗУЛЬТАТ: OK ==" else "== РЕЗУЛЬТАТ: Є ПОМИЛКИ ==")
        return ok
    }

    private fun logRoots(log: (String) -> Unit) {
        try {
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val subjects = ks.aliases().toList().mapNotNull { (ks.getCertificate(it) as? X509Certificate)?.subjectX500Principal?.name }
            log("системних CA: ${subjects.size}")
            INTERESTING_ROOTS.forEach { root -> log("  CA '$root': ${subjects.count { root in it }}") }
        } catch (e: Exception) {
            log("AndroidCAStore недоступний (${e.javaClass.simpleName}) — це не Android або інше сховище")
        }
    }

    /** Проходить редиректи вручну, перевіряючи TLS на кожному хості. */
    private fun follow(start: String, log: (String) -> Unit): Boolean {
        var url = start
        repeat(MAX_REDIRECTS) {
            val location = connectForLocation(url, log) ?: return false
            if (location.isEmpty()) return true
            url = URI(url).resolve(location).toString()
        }
        log("  забагато редиректів")
        return false
    }

    private fun connect(url: String, followRedirects: Boolean, log: (String) -> Unit): Boolean =
        connectForLocation(url, log, followRedirects) != null

    /** null — помилка; "" — кінцева відповідь; інакше Location. */
    private fun connectForLocation(url: String, log: (String) -> Unit, followRedirects: Boolean = false): String? {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        return try {
            c.instanceFollowRedirects = followRedirects
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.requestMethod = "HEAD"
            c.setRequestProperty("User-Agent", "treadmill-tls-check")
            val code = c.responseCode
            val host = c.url.host
            val tls = (c as? HttpsURLConnection)?.let { https ->
                val chain = https.serverCertificates.filterIsInstance<X509Certificate>()
                val top = chain.lastOrNull()?.issuerX500Principal?.name ?: "?"
                "шифр=${https.cipherSuite} ланцюжок=${chain.size} верхній видавець=\"$top\""
            } ?: "без TLS"
            log("OK   $host HTTP $code $tls")
            if (code in 300..399) c.getHeaderField("Location").orEmpty().ifEmpty { null } ?: "" else ""
        } catch (e: Exception) {
            var cause: Throwable? = e
            val chain = StringBuilder()
            while (cause != null) {
                chain.append(" <- ").append(cause.javaClass.name).append(": ").append(cause.message)
                cause = cause.cause.takeIf { it !== cause }
            }
            log("FAIL $url$chain")
            null
        } finally {
            c.disconnect()
        }
    }

    private const val TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 5
}
