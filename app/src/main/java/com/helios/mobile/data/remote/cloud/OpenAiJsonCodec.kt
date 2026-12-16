package com.helios.mobile.data.remote.cloud

/**
 * Lightweight, zero-dependency RFC-8259 JSON serializer and strict recursive-descent parser for
 * OpenAI-compatible proxy payloads.
 *
 * Pure Kotlin execution ensures identical behavior on Android ART and plain JVM unit tests without
 * relying on `android.jar` `org.json` stubs or external serialization plugins.
 */
internal object OpenAiJsonCodec {

    sealed interface JsonValue {
        data class Obj(val fields: Map<String, JsonValue>) : JsonValue {
            operator fun get(key: String): JsonValue? = fields[key]

            fun stringOrNull(key: String): String? = (fields[key] as? Str)?.value

            fun objOrNull(key: String): Obj? = fields[key] as? Obj

            fun arrOrNull(key: String): Arr? = fields[key] as? Arr
        }

        data class Arr(val items: List<JsonValue>) : JsonValue
        data class Str(val value: String) : JsonValue
        data class Num(val raw: String) : JsonValue
        data class Bool(val value: Boolean) : JsonValue
        data object Null : JsonValue
    }

    class JsonParseException(message: String) : IllegalArgumentException(message)

    fun encodeChatCompletionRequest(request: OpenAiChatCompletionRequest): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"model\":").appendQuoted(request.model)
        sb.append(",\"messages\":[")
        request.messages.forEachIndexed { index, msg ->
            if (index > 0) sb.append(',')
            sb.append("{\"role\":").appendQuoted(msg.role.wireValue)
            sb.append(",\"content\":").appendQuoted(msg.content)
            sb.append('}')
        }
        sb.append(']')
        sb.append(",\"stream\":").append(request.stream)
        sb.append(",\"temperature\":").append(request.temperature)
        request.maxTokens?.let { tokens ->
            sb.append(",\"max_tokens\":").append(tokens)
        }
        if (request.metadata.isNotEmpty()) {
            sb.append(",\"metadata\":{")
            request.metadata.entries.forEachIndexed { index, entry ->
                if (index > 0) sb.append(',')
                sb.appendQuoted(entry.key).append(':').appendQuoted(entry.value)
            }
            sb.append('}')
        }
        sb.append('}')
        return sb.toString()
    }

    fun parseObject(json: String): JsonValue.Obj {
        val parser = Parser(json)
        val root = parser.parseRootObject()
        return root
    }

    private fun StringBuilder.appendQuoted(value: String): StringBuilder {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u00")
                        append(ch.code.toString(16).padStart(2, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
        return this
    }

    private class Parser(private val input: String) {
        private var pos = 0

        fun parseRootObject(): JsonValue.Obj {
            skipWhitespace()
            if (pos >= input.length) {
                throw JsonParseException("Empty JSON payload.")
            }
            val value = parseObject()
            skipWhitespace()
            if (pos < input.length) {
                throw JsonParseException("Unexpected trailing characters at index $pos.")
            }
            return value
        }

        private fun parseValue(): JsonValue {
            skipWhitespace()
            if (pos >= input.length) {
                throw JsonParseException("Unexpected end of JSON at index $pos.")
            }
            return when (val ch = input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonValue.Str(parseString())
                't' -> parseLiteral("true", JsonValue.Bool(true))
                'f' -> parseLiteral("false", JsonValue.Bool(false))
                'n' -> parseLiteral("null", JsonValue.Null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("Unexpected character '$ch' at index $pos.")
            }
        }

        private fun parseObject(): JsonValue.Obj {
            expect('{')
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonValue.Obj(emptyMap())
            }
            val map = LinkedHashMap<String, JsonValue>()
            while (true) {
                skipWhitespace()
                if (peek() != '"') {
                    throw JsonParseException("Expected object key string at index $pos.")
                }
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonValue.Obj(map)
                    }
                    else -> throw JsonParseException("Expected ',' or '}' at index $pos.")
                }
            }
        }

        private fun parseArray(): JsonValue.Arr {
            expect('[')
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonValue.Arr(emptyList())
            }
            val list = ArrayList<JsonValue>()
            while (true) {
                list += parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonValue.Arr(list)
                    }
                    else -> throw JsonParseException("Expected ',' or ']' at index $pos.")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= input.length) {
                            throw JsonParseException("Unterminated escape sequence.")
                        }
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(parseUnicodeEscape())
                            else -> throw JsonParseException("Invalid escape '\\$esc' at index ${pos - 1}.")
                        }
                    }
                    ch.code < 0x20 -> throw JsonParseException("Unescaped control char in string at index ${pos - 1}.")
                    else -> sb.append(ch)
                }
            }
            throw JsonParseException("Unterminated string literal.")
        }

        private fun parseUnicodeEscape(): Char {
            if (pos + 4 > input.length) {
                throw JsonParseException("Incomplete unicode escape at index $pos.")
            }
            val hex = input.substring(pos, pos + 4)
            pos += 4
            val code = hex.toIntOrNull(16)
                ?: throw JsonParseException("Invalid unicode escape '\\u$hex'.")
            return code.toChar()
        }

        private fun parseLiteral(expected: String, result: JsonValue): JsonValue {
            if (!input.regionMatches(pos, expected, 0, expected.length)) {
                throw JsonParseException("Expected '$expected' at index $pos.")
            }
            pos += expected.length
            return result
        }

        private fun parseNumber(): JsonValue.Num {
            val start = pos
            if (peek() == '-') pos++
            if (pos >= input.length) throw JsonParseException("Invalid number at index $start.")
            if (input[pos] == '0') {
                pos++
            } else if (input[pos] in '1'..'9') {
                while (pos < input.length && input[pos] in '0'..'9') pos++
            } else {
                throw JsonParseException("Invalid number digit at index $pos.")
            }
            if (pos < input.length && input[pos] == '.') {
                pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw JsonParseException("Invalid fractional number at index $pos.")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw JsonParseException("Invalid exponent at index $pos.")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            return JsonValue.Num(input.substring(start, pos))
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos] in charArrayOf(' ', '\t', '\r', '\n')) {
                pos++
            }
        }

        private fun expect(ch: Char) {
            if (pos >= input.length || input[pos] != ch) {
                throw JsonParseException("Expected '$ch' at index $pos.")
            }
            pos++
        }

        private fun peek(): Char? = if (pos < input.length) input[pos] else null
    }
}
