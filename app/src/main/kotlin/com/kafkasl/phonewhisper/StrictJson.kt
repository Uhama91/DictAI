package com.kafkasl.phonewhisper

/** Minimal strict JSON reader/writer for the one structured field accepted from the local LLM. */
internal object StrictJson {
    private object JsonNull

    fun quote(value: String): String = buildString {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) append("\\u%04x".format(char.code)) else append(char)
            }
        }
        append('"')
    }

    internal fun extractTextObject(value: String): String? {
        val parser = Parser(value)
        val obj = parser.objectValue() ?: return null
        if (!parser.finished() || obj.size != 1) return null
        return obj["text"] as? String
    }

    private class Parser(private val input: String) {
        private var index = 0

        fun finished(): Boolean { skipSpace(); return index == input.length }
        fun value(): Any? {
            skipSpace()
            return when (input.getOrNull(index)) {
                '{' -> objectValue()
                '[' -> arrayValue()
                '"' -> stringValue()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", JsonNull)
                '-', in '0'..'9' -> numberValue()
                else -> null
            }
        }

        fun objectValue(): Map<String, Any?>? {
            if (!take('{')) return null
            val result = linkedMapOf<String, Any?>()
            skipSpace()
            if (take('}')) return result
            while (true) {
                val key = stringValue() ?: return null
                if (!take(':')) return null
                val value = value() ?: return null
                if (result.put(key, value) != null) return null
                if (take('}')) return result
                if (!take(',')) return null
            }
        }

        private fun arrayValue(): List<Any?>? {
            if (!take('[')) return null
            val result = mutableListOf<Any?>()
            skipSpace()
            if (take(']')) return result
            while (true) {
                result += value() ?: return null
                if (take(']')) return result
                if (!take(',')) return null
            }
        }

        private fun stringValue(): String? {
            if (!take('"')) return null
            val result = StringBuilder()
            while (index < input.length) {
                when (val char = input[index++]) {
                    '"' -> return result.toString()
                    '\\' -> when (val escaped = input.getOrNull(index++) ?: return null) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            if (index + 4 > input.length) return null
                            val hex = input.substring(index, index + 4)
                            result.append(hex.toIntOrNull(16)?.toChar() ?: return null)
                            index += 4
                        }
                        else -> return null
                    }
                    else -> if (char.code < 0x20) return null else result.append(char)
                }
            }
            return null
        }

        private fun numberValue(): String? {
            val start = index
            while (input.getOrNull(index)?.let { it.isDigit() || it in "-.+eE" } == true) index++
            return input.substring(start, index).takeIf { it.isNotEmpty() }
        }

        private fun literal(token: String, result: Any?): Any? =
            if (input.startsWith(token, index)) { index += token.length; result } else null

        private fun take(char: Char): Boolean {
            skipSpace()
            return if (input.getOrNull(index) == char) { index++; true } else false
        }

        private fun skipSpace() { while (input.getOrNull(index)?.isWhitespace() == true) index++ }
    }
}
