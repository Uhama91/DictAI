package com.kafkasl.phonewhisper

/**
 * Reduces tinyasr event batches into the snapshot shape used by the live transcriber.
 *
 * This class deliberately uses only the Kotlin standard library so that event handling stays
 * independent from Android's JSON implementation.
 */
class TinyAsrEventReducer {
    private val committedWords = mutableListOf<TinyAsrWord>()
    private var tentativeWords = mutableListOf<TinyAsrWord>()
    private var lastSnapshot = LiveStreamingTranscriber.TextSnapshot("", "", "")

    /** Applies one JSON event batch and returns the latest snapshot. */
    fun applyEventsJson(json: String): LiveStreamingTranscriber.TextSnapshot = synchronized(this) {
        val events = parseEvents(json) ?: return@synchronized lastSnapshot

        events.forEach(::applyEvent)
        buildSnapshot().also { snapshot -> lastSnapshot = snapshot }
    }

    /** Returns the latest snapshot without applying another event batch. */
    fun snapshot(): LiveStreamingTranscriber.TextSnapshot = synchronized(this) { lastSnapshot }

    private fun applyEvent(event: TinyJsonObject) {
        when ((event.values["type"] as? TinyJsonString)?.value) {
            "commit" -> {
                val words = parseWords(event.values["words"]) ?: return
                committedWords.addAll(words)
                tentativeWords.clear()
            }

            "replace" -> {
                val words = parseWords(event.values["words"]) ?: return
                committedWords.clear()
                committedWords.addAll(words)
                tentativeWords.clear()
            }

            "partial" -> {
                val open = parseWords(event.values["open"]).orEmpty()
                val tail = parseWords(event.values["tail"]).orEmpty()
                tentativeWords.clear()
                tentativeWords.addAll(open)
                tentativeWords.addAll(tail)
            }
        }
    }

    private fun buildSnapshot(): LiveStreamingTranscriber.TextSnapshot {
        val committed = assembleWords(committedWords)
        val tentative = assembleWords(tentativeWords)
        val firstTentativeWord = tentativeWords.firstOrNull { normalizedText(it.text).isNotEmpty() }
        val tentativePrefix = if (
            committed.isNotEmpty() &&
            tentative.isNotEmpty() &&
            firstTentativeWord?.join != true &&
            !committed.trimEnd(' ').endsWith('\n')
        ) {
            " "
        } else {
            ""
        }
        val displayedTentative = tentativePrefix + tentative
        val full = committed + displayedTentative
        return LiveStreamingTranscriber.TextSnapshot(
            full = full,
            committed = committed,
            tentative = displayedTentative,
        )
    }

    private fun assembleWords(words: List<TinyAsrWord>): String {
        val result = StringBuilder()
        words.forEach { word ->
            val text = normalizedText(word.text)
            if (text.isEmpty()) return@forEach

            if (result.isNotEmpty() && result.last() != '\n' && !word.join) {
                result.append(' ')
            }
            result.append(text)
        }
        return result.toString()
    }

    /** Removes spaces that would otherwise start, end, or follow a newline in the text. */
    private fun normalizedText(text: String): String {
        val result = StringBuilder(text.length)
        var atStart = true
        var afterNewline = false
        text.forEach { character ->
            if (character == ' ' && (atStart || afterNewline)) return@forEach
            result.append(character)
            atStart = false
            afterNewline = character == '\n'
        }
        return result.toString().trimEnd(' ')
    }

    private fun parseWords(value: TinyJsonValue?): List<TinyAsrWord>? {
        val array = value as? TinyJsonArray ?: return null
        return array.values.mapNotNull { value ->
            val word = value as? TinyJsonObject ?: return@mapNotNull null
            val text = (word.values["text"] as? TinyJsonString)?.value
                ?: return@mapNotNull null
            val join = (word.values["join"] as? TinyJsonBoolean)?.value ?: false
            TinyAsrWord(text = text, join = join)
        }
    }

    private fun parseEvents(json: String): List<TinyJsonObject>? {
        if (json.isBlank()) return null
        return try {
            val root = TinyJsonParser(json).parse()
            val array = root as? TinyJsonArray ?: return null
            array.values.filterIsInstance<TinyJsonObject>()
        } catch (_: Exception) {
            null
        }
    }
}

private data class TinyAsrWord(
    val text: String,
    val join: Boolean,
)

private sealed interface TinyJsonValue

private data class TinyJsonObject(val values: Map<String, TinyJsonValue>) : TinyJsonValue

private data class TinyJsonArray(val values: List<TinyJsonValue>) : TinyJsonValue

private data class TinyJsonString(val value: String) : TinyJsonValue

private data class TinyJsonNumber(val literal: String) : TinyJsonValue

private data class TinyJsonBoolean(val value: Boolean) : TinyJsonValue

private data object TinyJsonNull : TinyJsonValue

/** Minimal strict JSON parser covering the value types emitted by tinyasr. */
private class TinyJsonParser(private val source: String) {
    private var index = 0

    fun parse(): TinyJsonValue {
        skipWhitespace()
        val value = parseValue()
        skipWhitespace()
        if (index != source.length) fail("Unexpected trailing content")
        return value
    }

    private fun parseValue(): TinyJsonValue = when (peek()) {
        '{' -> parseObject()
        '[' -> parseArray()
        '"' -> TinyJsonString(parseString())
        't' -> parseLiteral("true", TinyJsonBoolean(true))
        'f' -> parseLiteral("false", TinyJsonBoolean(false))
        'n' -> parseLiteral("null", TinyJsonNull)
        '-', in '0'..'9' -> parseNumber()
        else -> fail("Unexpected character")
    }

    private fun parseObject(): TinyJsonObject {
        expect('{')
        skipWhitespace()
        val values = linkedMapOf<String, TinyJsonValue>()
        if (peek() == '}') {
            index++
            return TinyJsonObject(values)
        }

        while (true) {
            skipWhitespace()
            if (peek() != '"') fail("Object key must be a string")
            val key = parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            values[key] = parseValue()
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                '}' -> {
                    index++
                    return TinyJsonObject(values)
                }

                else -> fail("Expected ',' or '}'")
            }
        }
    }

    private fun parseArray(): TinyJsonArray {
        expect('[')
        skipWhitespace()
        val values = mutableListOf<TinyJsonValue>()
        if (peek() == ']') {
            index++
            return TinyJsonArray(values)
        }

        while (true) {
            skipWhitespace()
            values += parseValue()
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                ']' -> {
                    index++
                    return TinyJsonArray(values)
                }

                else -> fail("Expected ',' or ']'")
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val result = StringBuilder()
        while (true) {
            val character = next()
            when {
                character == '"' -> return result.toString()
                character == '\\' -> result.append(parseEscape())
                character.code < 0x20 -> fail("Unescaped control character in string")
                else -> result.append(character)
            }
        }
    }

    private fun parseEscape(): Char {
        return when (val escaped = next()) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                if (index + 4 > source.length) fail("Incomplete unicode escape")
                val digits = source.substring(index, index + 4)
                index += 4
                digits.toIntOrNull(16)?.toChar()
                    ?: fail("Invalid unicode escape")
            }

            else -> fail("Invalid escape sequence")
        }
    }

    private fun parseNumber(): TinyJsonNumber {
        val start = index
        if (peek() == '-') index++
        when (peek()) {
            '0' -> {
                index++
            }

            in '1'..'9' -> while (isAsciiDigit(peek())) index++
            else -> fail("Invalid number")
        }

        if (peek() == '.') {
            index++
            if (!isAsciiDigit(peek())) fail("Invalid number fraction")
            while (isAsciiDigit(peek())) index++
        }

        if (peek() == 'e' || peek() == 'E') {
            index++
            if (peek() == '+' || peek() == '-') index++
            if (!isAsciiDigit(peek())) fail("Invalid number exponent")
            while (isAsciiDigit(peek())) index++
        }
        return TinyJsonNumber(source.substring(start, index))
    }

    private fun isAsciiDigit(character: Char?): Boolean =
        character != null && character in '0'..'9'

    private fun parseLiteral(literal: String, value: TinyJsonValue): TinyJsonValue {
        if (!source.startsWith(literal, index)) fail("Invalid literal")
        index += literal.length
        return value
    }

    private fun skipWhitespace() {
        while (peek() == ' ' || peek() == '\t' || peek() == '\n' || peek() == '\r') {
            index++
        }
    }

    private fun expect(character: Char) {
        if (next() != character) fail("Expected '$character'")
    }

    private fun peek(): Char? = source.getOrNull(index)

    private fun next(): Char {
        val character = source.getOrNull(index) ?: fail("Unexpected end of JSON")
        index++
        return character
    }

    private fun fail(message: String): Nothing {
        throw IllegalArgumentException("$message at index $index")
    }
}
