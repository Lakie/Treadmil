package io.github.lakie.treadmill.companion.core

/**
 * Minimal JSON for the control channel (no dependencies; org.json is not on the plain JVM).
 * Values: Map<String, Any?>, List<Any?>, String, Long, Double, Boolean, null.
 */
public object Json {
    public class ParseException(message: String) : Exception(message)

    public fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (!p.atEnd()) throw ParseException("trailing data at ${p.pos}")
        return v
    }

    public fun write(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v)
            is Double -> {
                require(v.isFinite()) { "JSON has no NaN/Infinity" }
                if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) sb.append(v.toLong()) else sb.append(v)
            }
            is Float -> write(v.toDouble(), sb)
            is String -> string(v, sb)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    string(k as String, sb)
                    sb.append(':')
                    write(value, sb)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    write(item, sb)
                }
                sb.append(']')
            }
            is IntArray -> write(v.toList(), sb)
            else -> throw IllegalArgumentException("cannot encode ${v::class}")
        }
    }

    private fun string(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ' || c == '\u2028' || c == '\u2029') {
                    sb.append("\\u").append(String.format("%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun ws() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }

        fun fail(msg: String): Nothing = throw ParseException("$msg at $pos")

        fun value(depth: Int): Any? {
            if (depth > 32) fail("nesting too deep")
            if (atEnd()) fail("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else fail("unexpected '$c'")
            }
        }

        fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) fail("bad literal")
            pos += word.length
            return v
        }

        fun obj(depth: Int): Map<String, Any?> {
            pos++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return m
            }
            while (true) {
                ws()
                if (atEnd() || s[pos] != '"') fail("expected key")
                val k = str()
                ws()
                if (atEnd() || s[pos] != ':') fail("expected ':'")
                pos++
                ws()
                m[k] = value(depth + 1)
                ws()
                if (atEnd()) fail("unexpected end")
                when (s[pos++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        fun arr(depth: Int): List<Any?> {
            pos++
            val l = ArrayList<Any?>()
            ws()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return l
            }
            while (true) {
                ws()
                l += value(depth + 1)
                ws()
                if (atEnd()) fail("unexpected end")
                when (s[pos++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        fun str(): String {
            pos++
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) fail("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) fail("bad escape")
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("bad \\u escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: fail("bad \\u escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    c < ' ' -> fail("control character in string")
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Any {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && s[pos] in "0123456789.eE+-") pos++
            val t = s.substring(start, pos)
            if (t == "-" || t.isEmpty()) fail("bad number")
            val isInt = t.none { it == '.' || it == 'e' || it == 'E' }
            return if (isInt) {
                t.toLongOrNull() ?: t.toDoubleOrNull() ?: fail("bad number")
            } else {
                t.toDoubleOrNull() ?: fail("bad number")
            }
        }
    }
}
