package com.fuzevpn.android.stealth

/**
 * RFC 8259 reader and writer for the stealth records. Android's org.json accepts unquoted names,
 * single quotes, comments and duplicate members (the last one wins), and the JVM's org.json does
 * not: this reader behaves the same everywhere and refuses all of them, as well as anything after
 * the value, unpaired surrogates and nesting deeper than [MAX_DEPTH].
 *
 * Objects are read as maps in member order, arrays as lists, numbers as [JsonNumber] (their text),
 * the literals as Boolean and null.
 */
internal object StealthJson {
    private const val MAX_DEPTH = 8
    private const val MAX_NUMBER_LENGTH = 32
    private const val HEX = "0123456789abcdef"
    private val numberPattern = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /** A JSON number as written: only [intOrNull] interprets it, so no value is ever rounded. */
    class JsonNumber(val text: String) {
        fun intOrNull(): Int? = text.takeIf { integer.matches(it) }?.toLongOrNull()
            ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

        override fun equals(other: Any?) = other is JsonNumber && other.text == text
        override fun hashCode() = text.hashCode()
        override fun toString() = text

        private companion object {
            val integer = Regex("-?(0|[1-9][0-9]{0,9})")
        }
    }

    /** Throws IllegalArgumentException on anything but exactly one JSON value. */
    fun parse(text: String): Any? = Reader(text).document()

    /** Writes maps (String names), lists, strings, Int, Long, Boolean, [JsonNumber] and null. */
    fun write(value: Any?): String = StringBuilder().also { append(it, value) }.toString()

    private fun append(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> quote(out, value)
            is Boolean, is Int, is Long, is JsonNumber -> out.append(value.toString())
            is Map<*, *> -> {
                out.append('{')
                value.entries.forEachIndexed { index, (name, member) ->
                    if (index > 0) out.append(',')
                    quote(out, name as? String ?: throw IllegalArgumentException("json_name"))
                    out.append(':')
                    append(out, member)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    append(out, item)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("json_value")
        }
    }

    private fun quote(out: StringBuilder, value: String) {
        out.append('"')
        for (character in value) {
            when {
                character == '"' -> out.append("\\\"")
                character == '\\' -> out.append("\\\\")
                character < ' ' -> out.append("\\u00").append(HEX[character.code shr 4]).append(HEX[character.code and 15])
                else -> out.append(character)
            }
        }
        out.append('"')
    }

    private class Reader(private val text: String) {
        private var index = 0

        fun document(): Any? {
            val value = value(0)
            skipWhitespace()
            if (index != text.length) fail()
            return value
        }

        private fun value(depth: Int): Any? {
            skipWhitespace()
            if (index >= text.length) fail()
            return when (text[index]) {
                '{' -> member(depth + 1)
                '[' -> array(depth + 1)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun member(depth: Int): Map<String, Any?> {
            if (depth > MAX_DEPTH) fail()
            index++
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                return result
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail()
                val name = string()
                if (result.containsKey(name)) fail()
                skipWhitespace()
                if (next() != ':') fail()
                result[name] = value(depth)
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    '}' -> return result
                    else -> fail()
                }
            }
        }

        private fun array(depth: Int): List<Any?> {
            if (depth > MAX_DEPTH) fail()
            index++
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                index++
                return result
            }
            while (true) {
                result += value(depth)
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    ']' -> return result
                    else -> fail()
                }
            }
        }

        private fun string(): String {
            index++
            val out = StringBuilder()
            while (true) {
                val character = next()
                when {
                    character == '"' -> return out.toString()
                    character == '\\' -> escape(out)
                    character < ' ' -> fail()
                    Character.isHighSurrogate(character) -> {
                        if (!Character.isLowSurrogate(next())) fail()
                        out.append(character).append(text[index - 1])
                    }
                    Character.isLowSurrogate(character) -> fail()
                    else -> out.append(character)
                }
            }
        }

        private fun escape(out: StringBuilder) {
            when (next()) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                '/' -> out.append('/')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    val unit = hexUnit()
                    when {
                        Character.isHighSurrogate(unit) -> {
                            if (next() != '\\' || next() != 'u') fail()
                            val low = hexUnit()
                            if (!Character.isLowSurrogate(low)) fail()
                            out.append(unit).append(low)
                        }
                        Character.isLowSurrogate(unit) -> fail()
                        else -> out.append(unit)
                    }
                }
                else -> fail()
            }
        }

        private fun hexUnit(): Char {
            if (index + 4 > text.length) fail()
            val digits = text.substring(index, index + 4)
            if (!digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail()
            index += 4
            return digits.toInt(16).toChar()
        }

        private fun number(): JsonNumber {
            val start = index
            while (index < text.length && text[index] in "+-.0123456789eE") index++
            val token = text.substring(start, index)
            if (token.length > MAX_NUMBER_LENGTH || !numberPattern.matches(token)) fail()
            return JsonNumber(token)
        }

        private fun literal(word: String, value: Boolean?): Boolean? {
            if (!text.startsWith(word, index)) fail()
            index += word.length
            return value
        }

        private fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\n\r") index++
        }

        private fun peek(): Char = if (index < text.length) text[index] else fail()

        private fun next(): Char = if (index < text.length) text[index++] else fail()

        private fun fail(): Nothing = throw IllegalArgumentException("json_syntax")
    }
}
