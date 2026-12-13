package com.kafkasl.phonewhisper

import java.util.Locale

internal data class VocabularyEntry(
    val lineIndex: Int,
    val rawLine: String,
    val source: String,
    val target: String?,
)

internal object VocabularyEntries {
    private val whitespace = Regex("[\\s\\u00a0]+")

    fun parse(raw: String): List<VocabularyEntry> = buildList {
        raw.lines().withIndex().forEach { (index, line) ->
            if (line.isBlank()) return@forEach
            val trimmed = line.trim()
            if (trimmed.contains("=>")) {
                val parts = trimmed.split("=>", limit = 2)
                val source = parts[0].trim()
                val target = parts[1].trim().ifEmpty { null }
                add(VocabularyEntry(lineIndex = index, rawLine = line, source = source, target = target))
            } else {
                add(VocabularyEntry(lineIndex = index, rawLine = line, source = trimmed, target = null))
            }
        }
    }

    fun filter(entries: List<VocabularyEntry>, query: String): List<VocabularyEntry> {
        if (query.isBlank()) return entries
        val needle = query.trim()
        return entries.filter { entry ->
            entry.rawLine.contains(needle, ignoreCase = true) ||
                entry.source.contains(needle, ignoreCase = true) ||
                (entry.target?.contains(needle, ignoreCase = true) == true)
        }
    }

    fun addLine(raw: String, line: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.contains('\n') || trimmed.contains('\r')) return raw
        val normalizedNew = normalizeLine(trimmed)
        val existingLines = raw.lines()
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        if (existingLines.any { !it.isBlank() && normalizeLine(it) == normalizedNew }) return raw
        return if (existingLines.isEmpty()) trimmed else (existingLines + trimmed).joinToString("\n")
    }

    fun updateLine(raw: String, lineIndex: Int, newLine: String): String {
        val lines = raw.lines().toMutableList()
        if (lineIndex !in lines.indices) return raw
        val trimmed = newLine.trim()
        if (trimmed.isEmpty()) {
            lines.removeAt(lineIndex)
        } else {
            lines[lineIndex] = trimmed
        }
        return lines.joinToString("\n")
    }

    fun removeLine(raw: String, lineIndex: Int): String {
        val lines = raw.lines().toMutableList()
        if (lineIndex !in lines.indices) return raw
        lines.removeAt(lineIndex)
        return lines.joinToString("\n")
    }

    private fun normalizePart(value: String): String =
        value.trim().replace(whitespace, " ").lowercase(Locale.ROOT)

    private fun normalizeLine(line: String): String {
        val trimmed = line.trim()
        if (!trimmed.contains("=>")) return normalizePart(trimmed)
        val parts = trimmed.split("=>", limit = 2)
        return "${normalizePart(parts[0])} => ${normalizePart(parts[1])}"
    }
}
