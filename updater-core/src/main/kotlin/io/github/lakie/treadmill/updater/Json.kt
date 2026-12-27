package io.github.lakie.treadmill.updater

/**
 * Мінімальний строгий JSON-парсер для маніфесту (без залежностей: на API 23 `org.json` є,
 * а на JVM у тестах — ні; бібліотека заради одного маленького файлу не потрібна).
 * Об'єкти — [Map], масиви — [List], числа — [Long] або [Double], `null` — [JsonNull].
 */
internal object Json {
    object JsonNull

    class JsonException(message: String) : Exception(message)

    fun parse(text: String): Any {
        val p = Parser(text)
        p.skipWs()
        val value = p.value(0)
        p.skipWs()
        if (!p.atEnd()) throw JsonException("зайві символи на позиції ${p.pos}")
        return value
    }

    private class Parser(val s: String) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }

        fun value(depth: Int): Any {
            if (depth > MAX_DEPTH) throw JsonException("завелика вкладеність")
            if (atEnd()) throw JsonException("неочікуваний кінець")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", JsonNull)
                else -> if (c == '-' || c in '0'..'9') num() else throw JsonException("неочікуваний '$c' на позиції $pos")
            }
        }

        private fun literal(word: String, v: Any): Any {
            if (!s.startsWith(word, pos)) throw JsonException("очікувалось $word на позиції $pos")
            pos += word.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any> {
            pos++
            val m = LinkedHashMap<String, Any>()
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
                if (m.containsKey(k)) throw JsonException("повторний ключ '$k'")
                m[k] = value(depth + 1)
                skipWs()
                when (next()) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw JsonException("очікувалось , або } на позиції ${pos - 1}")
                }
            }
        }

        private fun arr(depth: Int): List<Any> {
            pos++
            val l = ArrayList<Any>()
            skipWs()
            if (peek() == ']') {
                pos++
                return l
            }
            while (true) {
                skipWs()
                l += value(depth + 1)
                skipWs()
                when (next()) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw JsonException("очікувалось , або ] на позиції ${pos - 1}")
                }
            }
        }

        private fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonException("незакритий рядок")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        when (val e = next()) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonException("обрізаний \\u")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: throw JsonException("поганий \\u")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonException("поганий escape \\$e")
                        }
                    }
                    c < ' ' -> throw JsonException("керівний символ у рядку")
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Any {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val t = s.substring(start, pos)
            if (!NUMBER.matches(t)) throw JsonException("погане число '$t'")
            return t.toLongOrNull() ?: t.toDouble()
        }

        private fun peek(): Char = if (atEnd()) throw JsonException("неочікуваний кінець") else s[pos]

        private fun next(): Char = peek().also { pos++ }

        private fun expect(c: Char) {
            if (next() != c) throw JsonException("очікувалось '$c' на позиції ${pos - 1}")
        }
    }

    private const val MAX_DEPTH = 16
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
}
