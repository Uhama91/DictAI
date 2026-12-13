package com.kafkasl.phonewhisper

/**
 * DictAI LFM2.5 ultra-short training-matched prompt builder, strict GBNF JSON grammar,
 * and anti-leakage output extractor (including zero-HTML guard).
 * Untrusted dictation text is always enclosed in `<transcript>...</transcript>` with control tokens neutralized.
 */
internal object LfmFormattingPrompt {
    const val JSON_TEXT_GBNF = """root ::= "{" ws "\"text\"" ws ":" ws "\"" chars "\"" ws "}"
ws ::= [ \t\n]*
chars ::= char*
char ::= [^"\\\x00-\x1F] | "\\" (["\\/bfnrt] | "u" hex hex hex hex)
hex ::= [0-9a-fA-F]"""

    private val HTML_TAG = Regex("""<\s*/?\s*(?:p|br|div|span|ul|ol|li|b|i|strong|em|h[1-6]|html|body)\b""", RegexOption.IGNORE_CASE)

    fun build(
        transcript: String,
        format: PostProcessingFormat,
        language: DictationLanguage,
        protectedTerms: List<String>,
    ): String {
        val cleanTerms = protectedTerms.map(::sanitize).filter { it.isNotBlank() }.distinct()
        val systemPrompt = buildString {
            append(modePrompt(format))
            if (cleanTerms.isNotEmpty()) {
                append("\nTermes protégés : ${cleanTerms.joinToString(", ")}")
            }
            if (NoteImageMarkers.markers(transcript).isNotEmpty()) {
                append("\n${NoteImageMarkers.INSTRUCTIONS.trim()}")
            }
        }

        return buildString {
            append("<|startoftext|><|im_start|>system\n")
            append(systemPrompt)
            append("<|im_end|>\n")
            append("<|im_start|>user\n<transcript>\n")
            append(sanitize(transcript))
            append("\n</transcript><|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }

    fun extractOutput(
        rawOutput: String?,
        sourceTranscript: String,
        protectedTerms: List<String>,
    ): String? {
        val trimmedRaw = rawOutput?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val extracted = StrictJson.extractTextObject(trimmedRaw)?.trim() ?: return null
        if (extracted.isBlank() || "<|" in extracted || "<think>" in extracted || "</think>" in extracted ||
            HTML_TAG.containsMatchIn(extracted)
        ) {
            return null
        }
        val preservedTerms = protectedTerms
            .filter { it.isNotBlank() }
            .distinct()
            .all { term ->
                val matcher = Regex(Regex.escape(term))
                matcher.findAll(extracted).count() >= matcher.findAll(sourceTranscript).count()
            }
        if (!preservedTerms) return null
        if (!NoteImageMarkers.preserved(sourceTranscript, extracted)) return null
        return extracted
    }

    private fun sanitize(value: String): String = value
        .replace("<|", "< |")
        .replace("</transcript>", "< /transcript>", ignoreCase = true)
        .replace("<transcript>", "< transcript>", ignoreCase = true)

    private fun modePrompt(format: PostProcessingFormat): String = when (format.id) {
        "list" -> "DictAI mode=list. Formate la dictée en liste à puces « • » dans un JSON {\"text\":\"...\"}."
        "email" -> "DictAI mode=email. Formate la dictée en e-mail structuré dans un JSON {\"text\":\"...\"}."
        else -> "DictAI mode=normal. Formate la dictée dans un JSON {\"text\":\"...\"}."
    }
}
