package io.github.lakie.treadmill.diag

/**
 * Фільтр секретів для журналу: усе, що йде в файл (і в zip, і по мережі), проходить через нього.
 * Другий рубіж: самі виклики журналу не пишуть токенів, email, пароля, серійника чи MAC, але рядок
 * помилки чи logcat може їх нести.
 */
public object Redact {
    private val rules: List<Pair<Regex, String>> = listOf(
        // Заголовки й пари ключ=значення з секретами.
        Regex("""(?i)\b(bearer|oauth)\s+[^\s,;"']+""") to "$1 <secret>",
        Regex("""(?i)\b(oauth_[a-z_]*|access_token|refresh_token|mfa_token|id_token|token|secret|password|passwd|pwd|pin|ticket|cookie|set-cookie|authorization|consumer_key|consumer_secret)(["']?\s*[=:]\s*["']?)[^\s&,;"']+""") to "$1$2<secret>",
        // Квиток SSO Garmin.
        Regex("""\bST-[A-Za-z0-9._-]{4,}""") to "<ticket>",
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""") to "<email>",
        Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b""") to "<mac>",
        Regex("""(?i)\b(serial(?:no|number)?|ro\.serialno|ro\.boot\.serialno|android_id|imei|ssid|bssid)(\s*[=:]\s*)\S+""") to "$1$2<secret>",
        // Довгі непрозорі рядки (токени, ключі, хеші): 32+ символи base64/hex без пробілів.
        Regex("""[A-Za-z0-9+/_-]{32,}={0,2}""") to "<secret>",
    )

    public fun line(s: String): String {
        var out = s
        for ((re, repl) in rules) out = re.replace(out, repl)
        // Керівні символи (крім табуляції) — у пробіли: один запис — один рядок.
        return buildString(out.length) { for (c in out) append(if (c < ' ' && c != '\t') ' ' else c) }
    }
}
