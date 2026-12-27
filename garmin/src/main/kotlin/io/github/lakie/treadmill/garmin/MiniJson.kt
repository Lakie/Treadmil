package io.github.lakie.treadmill.garmin

/**
 * Мінімальний розбір JSON (RFC 8259) для відповідей Garmin: об'єкт → `Map<String, Any?>`, масив →
 * `List<Any?>`, число → `Double`, рядок, `Boolean`, `null`. Без залежностей: `org.json` є лише в
 * Android, а серіалізаційні бібліотеки тягнуть плагіни й рефлексію.
 *
 * Глибина й розмір обмежені: відповідь, що змінила формат, дає [JsonException], а не падіння.
 */
public object MiniJson {
    private const val MAX_DEPTH = 64
    public const val MAX_LENGTH: Int = 1_000_000

    public fun parse(text: String): Any? {
        if (text.length > MAX_LENGTH) throw JsonException("завеликий JSON")
        val p = Parser(text)
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        if (p.pos != text.length) throw JsonException("зайві символи на позиції ${p.pos}")
        return v
    }

    /** Об'єкт або [JsonException]. */
    @Suppress("UNCHECKED_CAST")
    public fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: throw JsonException("очікувався об'єкт")

    private class Parser(val s: String) {
        var pos = 0

        fun skipWs() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }

        fun value(depth: Int): Any? {
            if (depth >= MAX_DEPTH) throw JsonException("завелика вкладеність")
            if (pos >= s.length) throw JsonException("неочікуваний кінець")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonException("неочікуваний символ на позиції $pos")
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw JsonException("неочікуваний символ на позиції $pos")
            pos += word.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            pos++
            val m = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return m
            }
            while (true) {
                skipWs()
                if (peek() != '"') throw JsonException("очікувався ключ на позиції $pos")
                val k = str()
                skipWs()
                expect(':')
                skipWs()
                m[k] = value(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return m
                    }
                    else -> throw JsonException("очікувалось , або } на позиції $pos")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            pos++
            val l = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return l
            }
            while (true) {
                skipWs()
                l += value(depth + 1)
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return l
                    }
                    else -> throw JsonException("очікувалось , або ] на позиції $pos")
                }
            }
        }

        private fun str(): String {
            pos++
            val b = StringBuilder()
            while (true) {
                if (pos >= s.length) throw JsonException("незакритий рядок")
                val c = s[pos++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> {
                        if (pos >= s.length) throw JsonException("незакритий рядок")
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> b.append(e)
                            'b' -> b.append('\b')
                            'f' -> b.append('\u000C')
                            'n' -> b.append('\n')
                            'r' -> b.append('\r')
                            't' -> b.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonException("неповний \\u")
                                val hex = s.substring(pos, pos + 4)
                                // Рівно 4 hex-цифри: toIntOrNull приймає й «+1F», «-001».
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) throw JsonException("неправильний \\u")
                                b.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw JsonException("неправильне екранування")
                        }
                    }
                    c < ' ' -> throw JsonException("керівний символ у рядку")
                    else -> b.append(c)
                }
            }
        }

        private fun num(): Double {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            return s.substring(start, pos).toDoubleOrNull() ?: throw JsonException("неправильне число на позиції $start")
        }

        private fun peek(): Char? = if (pos < s.length) s[pos] else null

        private fun expect(c: Char) {
            if (peek() != c) throw JsonException("очікувалось $c на позиції $pos")
            pos++
        }
    }
}

public class JsonException(message: String) : Exception(message)

internal fun Map<String, Any?>.str(key: String): String? = this[key] as? String

internal fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Double)?.toLong()
