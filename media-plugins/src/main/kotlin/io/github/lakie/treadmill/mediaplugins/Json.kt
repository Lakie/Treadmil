package io.github.lakie.treadmill.mediaplugins

/** Мінімальний розбір JSON для plugin.json (об'єкти, масиви, рядки, числа, true/false/null). */
internal class Json private constructor(private val s: String) {
    private var i = 0

    companion object {
        fun parse(text: String): Any? {
            val p = Json(text)
            val v = p.value(0)
            p.ws()
            if (p.i != p.s.length) throw IllegalArgumentException("зайве після JSON")
            return v
        }
    }

    private fun value(depth: Int): Any? {
        if (depth > 32) throw IllegalArgumentException("завелика вкладеність")
        ws()
        if (i >= s.length) throw IllegalArgumentException("кінець JSON")
        return when (val c = s[i]) {
            '{' -> obj(depth)
            '[' -> arr(depth)
            '"' -> str()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("символ '$c'")
        }
    }

    private fun obj(depth: Int): Map<String, Any?> {
        i++
        val m = LinkedHashMap<String, Any?>()
        ws()
        if (peek() == '}') {
            i++
            return m
        }
        while (true) {
            ws()
            if (peek() != '"') throw IllegalArgumentException("ключ")
            val k = str()
            ws()
            expect(':')
            if (m.containsKey(k)) throw IllegalArgumentException("ключ «$k» двічі")
            m[k] = value(depth + 1)
            ws()
            when (next()) {
                ',' -> continue
                '}' -> return m
                else -> throw IllegalArgumentException("очікували , або }")
            }
        }
    }

    private fun arr(depth: Int): List<Any?> {
        i++
        val l = ArrayList<Any?>()
        ws()
        if (peek() == ']') {
            i++
            return l
        }
        while (true) {
            l += value(depth + 1)
            ws()
            when (next()) {
                ',' -> continue
                ']' -> return l
                else -> throw IllegalArgumentException("очікували , або ]")
            }
        }
    }

    private fun str(): String {
        expect('"')
        val b = StringBuilder()
        while (true) {
            val c = next()
            when {
                c == '"' -> return b.toString()
                c == '\\' -> when (val e = next()) {
                    '"', '\\', '/' -> b.append(e)
                    'b' -> b.append('\b')
                    'f' -> b.append('\u000C')
                    'n' -> b.append('\n')
                    'r' -> b.append('\r')
                    't' -> b.append('\t')
                    'u' -> {
                        if (i + 4 > s.length) throw IllegalArgumentException("\\u")
                        val h = s.substring(i, i + 4)
                        if (!h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) throw IllegalArgumentException("\\u")
                        b.append(h.toInt(16).toChar())
                        i += 4
                    }
                    else -> throw IllegalArgumentException("екранування")
                }
                c < ' ' -> throw IllegalArgumentException("керівний символ у рядку")
                else -> b.append(c)
            }
        }
    }

    private fun num(): Number {
        val start = i
        if (peek() == '-') i++
        while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
        val t = s.substring(start, i)
        return t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw IllegalArgumentException("число")
    }

    private fun word(w: String, v: Any?): Any? {
        if (!s.startsWith(w, i)) throw IllegalArgumentException("слово")
        i += w.length
        return v
    }

    private fun ws() {
        while (i < s.length && s[i] in " \t\r\n") i++
    }

    private fun peek(): Char = if (i < s.length) s[i] else '\u0000'

    private fun next(): Char {
        if (i >= s.length) throw IllegalArgumentException("кінець JSON")
        return s[i++]
    }

    private fun expect(c: Char) {
        if (next() != c) throw IllegalArgumentException("очікували '$c'")
    }
}
