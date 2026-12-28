package io.github.lakie.treadmill.console.route

/**
 * Мінімальний потоковий розбір XML для GPX і TCX — свій, без сторонніх бібліотек і без
 * `javax.xml` (на API 23 немає StAX, а DOM тримав би весь файл деревом).
 *
 * Що вміє: теги з атрибутами, текст, коментарі, CDATA, інструкції `<?…?>`, `<!DOCTYPE …>`
 * (пропускається), стандартні сутності й числові `&#…;`. Чого навмисно не вміє: зовнішні
 * сутності й DTD — їх ніхто не розгортає, тож XXE неможливий за побудовою.
 *
 * Обірваний файл (годинник вимкнувся під час запису) — не помилка: [next] повертає null,
 * а [truncated] = true. Усе, що було до обриву, вже віддано.
 */
internal class XmlScanner(private val s: CharSequence) {
    private var i = 0

    var truncated: Boolean = false
        private set

    sealed class Event {
        /** [name] — локальна назва без префікса простору імен. */
        data class Start(val name: String, val attrs: Map<String, String>, val selfClosing: Boolean) : Event()
        data class End(val name: String) : Event()
        data class Text(val text: String) : Event()
    }

    fun next(): Event? {
        while (i < s.length) {
            if (s[i] != '<') return text()
            when {
                startsWith("<!--") -> if (!skipPast("-->")) return eof()
                startsWith("<![CDATA[") -> {
                    val from = i + 9
                    val end = indexOf("]]>", from)
                    if (end < 0) return eof()
                    i = end + 3
                    return Event.Text(s.subSequence(from, end).toString())
                }
                startsWith("<?") -> if (!skipPast("?>")) return eof()
                startsWith("<!") -> if (!skipDeclaration()) return eof()
                startsWith("</") -> {
                    val end = indexOf(">", i + 2)
                    if (end < 0) return eof()
                    val name = local(s.subSequence(i + 2, end).toString().trim())
                    i = end + 1
                    return Event.End(name)
                }
                else -> return tag() ?: eof()
            }
        }
        return null
    }

    private fun eof(): Event? {
        truncated = true
        i = s.length
        return null
    }

    private fun text(): Event {
        val end = indexOf("<", i).let { if (it < 0) s.length else it }
        val raw = s.subSequence(i, end).toString()
        i = end
        return Event.Text(decode(raw))
    }

    private fun tag(): Event? {
        var j = i + 1
        val nameStart = j
        while (j < s.length && !s[j].isWhitespace() && s[j] != '>' && s[j] != '/') j++
        if (j >= s.length) return null
        val name = local(s.subSequence(nameStart, j).toString())
        val attrs = HashMap<String, String>()
        while (true) {
            while (j < s.length && s[j].isWhitespace()) j++
            if (j >= s.length) return null
            when (s[j]) {
                '>' -> {
                    i = j + 1
                    return Event.Start(name, attrs, false)
                }
                '/' -> {
                    if (j + 1 >= s.length) return null
                    if (s[j + 1] == '>') {
                        i = j + 2
                        return Event.Start(name, attrs, true)
                    }
                    j++
                }
                else -> {
                    val aStart = j
                    while (j < s.length && s[j] != '=' && !s[j].isWhitespace() && s[j] != '>' && s[j] != '/') j++
                    if (j >= s.length) return null
                    val aName = local(s.subSequence(aStart, j).toString())
                    while (j < s.length && s[j].isWhitespace()) j++
                    if (j >= s.length) return null
                    if (s[j] != '=') {
                        // Атрибут без значення — не XML, але не причина губити точку.
                        attrs[aName] = ""
                        continue
                    }
                    j++
                    while (j < s.length && s[j].isWhitespace()) j++
                    if (j >= s.length) return null
                    val q = s[j]
                    if (q == '"' || q == '\'') {
                        val end = indexOf(q.toString(), j + 1)
                        if (end < 0) return null
                        attrs[aName] = decode(s.subSequence(j + 1, end).toString())
                        j = end + 1
                    } else {
                        val vStart = j
                        while (j < s.length && !s[j].isWhitespace() && s[j] != '>') j++
                        attrs[aName] = decode(s.subSequence(vStart, j).toString())
                    }
                }
            }
        }
    }

    /** `<!DOCTYPE …>` з можливою внутрішньою частиною `[ … ]` — пропускаємо цілком, нічого не розгортаємо. */
    private fun skipDeclaration(): Boolean {
        var j = i + 2
        var depth = 0
        while (j < s.length) {
            when (s[j]) {
                '[' -> depth++
                ']' -> depth--
                '>' -> if (depth <= 0) {
                    i = j + 1
                    return true
                }
            }
            j++
        }
        return false
    }

    private fun skipPast(marker: String): Boolean {
        val end = indexOf(marker, i + 2)
        if (end < 0) return false
        i = end + marker.length
        return true
    }

    private fun startsWith(p: String): Boolean {
        if (i + p.length > s.length) return false
        for (k in p.indices) if (s[i + k] != p[k]) return false
        return true
    }

    private fun indexOf(p: String, from: Int): Int {
        var j = from
        while (j + p.length <= s.length) {
            var ok = true
            for (k in p.indices) if (s[j + k] != p[k]) {
                ok = false
                break
            }
            if (ok) return j
            j++
        }
        return -1
    }

    companion object {
        fun local(name: String): String = name.substringAfterLast(':')

        /** Стандартні й числові сутності; невідомі лишаються як є (нічого не розгортаємо ззовні). */
        fun decode(raw: String): String {
            if (raw.indexOf('&') < 0) return raw
            val out = StringBuilder(raw.length)
            var k = 0
            while (k < raw.length) {
                val c = raw[k]
                if (c != '&') {
                    out.append(c)
                    k++
                    continue
                }
                val semi = raw.indexOf(';', k + 1)
                if (semi < 0 || semi - k > 10) {
                    out.append(c)
                    k++
                    continue
                }
                val ent = raw.substring(k + 1, semi)
                val rep: String? = when {
                    ent == "lt" -> "<"
                    ent == "gt" -> ">"
                    ent == "amp" -> "&"
                    ent == "quot" -> "\""
                    ent == "apos" -> "'"
                    ent.startsWith("#x") || ent.startsWith("#X") -> ent.substring(2).toIntOrNull(16)?.let(::codePoint)
                    ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.let(::codePoint)
                    else -> null
                }
                if (rep == null) {
                    out.append(c)
                    k++
                } else {
                    out.append(rep)
                    k = semi + 1
                }
            }
            return out.toString()
        }

        private fun codePoint(cp: Int): String? = if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null
    }
}
