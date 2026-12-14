package com.kafkasl.phonewhisper

import android.content.Context
import java.io.File
import java.io.FileOutputStream

internal data class MeetingSection(val start: Int, val subtitle: String)

internal data class MeetingCheckpoint(
    val sessionId: String,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val paragraphs: List<String>,
    val sections: List<MeetingSection>,
    val lastSegmentedParagraph: Int,
)

/**
 * Crash-safe atomic checkpoints for an in-progress long meeting.
 * Every mutation is written to `active-session.json.tmp`, fsynced, then
 * atomically renamed over `active-session.json`, so a process kill can never
 * leave a torn checkpoint behind. Drafts older than 30 days are purged.
 */
internal class MeetingSessionStore(
    private val root: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "meeting-checkpoints"))

    private val lock = Any()
    private val checkpointFile get() = File(root, FILE_NAME)
    private val tempFile get() = File(root, TEMP_NAME)

    fun startOrResume(sessionId: String): MeetingCheckpoint = synchronized(lock) {
        val existing = readLocked()
        if (existing != null && existing.sessionId == sessionId &&
            existing.paragraphs.isNotEmpty() && !isStale(existing, now())
        ) {
            return@synchronized existing
        }
        val checkpoint = MeetingCheckpoint(
            sessionId = sessionId,
            startedAtMs = now(),
            updatedAtMs = now(),
            paragraphs = emptyList(),
            sections = emptyList(),
            lastSegmentedParagraph = 0,
        )
        writeLocked(checkpoint)
        checkpoint
    }

    fun current(sessionId: String): MeetingCheckpoint? = synchronized(lock) {
        readLocked()?.takeIf { it.sessionId == sessionId }
    }

    fun saveParagraphs(sessionId: String, paragraphs: List<String>): MeetingCheckpoint? = synchronized(lock) {
        val base = readLocked()?.takeIf { it.sessionId == sessionId }
            ?: MeetingCheckpoint(sessionId, now(), now(), emptyList(), emptyList(), 0)
        val updated = base.copy(
            updatedAtMs = now(),
            paragraphs = paragraphs.toList(),
            lastSegmentedParagraph = base.lastSegmentedParagraph.coerceAtMost(paragraphs.size),
        )
        writeLocked(updated)
        updated
    }

    fun recordWindowSections(
        sessionId: String,
        windowFirstParagraph: Int,
        windowSize: Int,
        newSections: List<MeetingSection>,
        processedUpTo: Int,
    ): MeetingCheckpoint? = synchronized(lock) {
        val base = readLocked()?.takeIf { it.sessionId == sessionId } ?: return@synchronized null
        val isFirstWindow = windowFirstParagraph <= 1
        val byStart = base.sections.associateBy { it.start }.toMutableMap()
        newSections.forEach { section ->
            if (section.start !in windowFirstParagraph until (windowFirstParagraph + windowSize)) return@forEach
            if (!isFirstWindow && section.start < windowFirstParagraph + OVERLAP_GUARD) return@forEach
            byStart[section.start] = section
        }
        val upperBound = maxOf(base.paragraphs.size, windowFirstParagraph + windowSize - 1, processedUpTo)
        val merged = byStart.values
            .sortedBy { it.start }
            .filter { it.start in 1..upperBound }
        val updated = base.copy(
            updatedAtMs = now(),
            sections = merged,
            lastSegmentedParagraph = maxOf(base.lastSegmentedParagraph, processedUpTo),
        )
        writeLocked(updated)
        updated
    }

    fun loadActiveDraft(nowMs: Long = System.currentTimeMillis()): MeetingCheckpoint? = synchronized(lock) {
        val checkpoint = readLocked() ?: return@synchronized null
        if (checkpoint.paragraphs.isEmpty()) return@synchronized null
        if (isStale(checkpoint, nowMs)) {
            clearLocked()
            return@synchronized null
        }
        checkpoint
    }

    fun clearActiveDraft() = synchronized(lock) { clearLocked() }

    private fun isStale(checkpoint: MeetingCheckpoint, nowMs: Long): Boolean =
        nowMs - checkpoint.updatedAtMs >= STALE_MS

    private fun clearLocked() {
        runCatching { if (checkpointFile.exists()) checkpointFile.delete() }
        runCatching { if (tempFile.exists()) tempFile.delete() }
    }

    private fun readLocked(): MeetingCheckpoint? {
        if (!checkpointFile.isFile) return null
        return try {
            val parser = CheckpointJsonParser(checkpointFile.readText(Charsets.UTF_8))
            val sessionId = parser.stringField("sessionId")?.takeIf { it.isNotBlank() } ?: return null
            val paragraphs = parser.stringArrayField("paragraphs").orEmpty()
            val sections = parser.sectionArrayField("sections")
                .filter { it.start > 0 && it.subtitle.isNotBlank() }
                .sortedBy { it.start }
                .distinctBy { it.start }
            MeetingCheckpoint(
                sessionId = sessionId,
                startedAtMs = parser.longField("startedAtMs") ?: 0L,
                updatedAtMs = parser.longField("updatedAtMs") ?: 0L,
                paragraphs = paragraphs,
                sections = sections,
                lastSegmentedParagraph = parser.intField("lastSegmentedParagraph") ?: 0,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeLocked(checkpoint: MeetingCheckpoint) {
        if (!root.isDirectory && !root.mkdirs()) return
        val json = buildString {
            append("{\"sessionId\":")
            append(StrictJson.quote(checkpoint.sessionId))
            append(",\"startedAtMs\":").append(checkpoint.startedAtMs)
            append(",\"updatedAtMs\":").append(checkpoint.updatedAtMs)
            append(",\"paragraphs\":[")
            append(checkpoint.paragraphs.joinToString(",") { StrictJson.quote(it) })
            append("],\"sections\":[")
            append(checkpoint.sections.joinToString(",") { section ->
                "{\"start\":${section.start},\"subtitle\":${StrictJson.quote(section.subtitle)}}"
            })
            append("],\"lastSegmentedParagraph\":").append(checkpoint.lastSegmentedParagraph)
            append("}")
        }
        FileOutputStream(tempFile).use { output ->
            output.write(json.toByteArray(Charsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        if (!tempFile.renameTo(checkpointFile)) {
            if (checkpointFile.exists()) checkpointFile.delete()
            tempFile.renameTo(checkpointFile)
        }
    }

    companion object {
        const val FILE_NAME = "active-session.json"
        const val TEMP_NAME = "active-session.json.tmp"
        const val STALE_DAYS = 30L
        private const val STALE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val OVERLAP_GUARD = 2
    }
}

/** Tolerant field reader for our own checkpoint JSON (no org.json dependency). */
internal class CheckpointJsonParser(private val input: String) {
    fun stringField(name: String): String? {
        val key = "\"$name\""
        val keyIndex = input.indexOf(key)
        if (keyIndex < 0) return null
        var index = skipSpace(keyIndex + key.length)
        if (input.getOrNull(index) != ':') return null
        index = skipSpace(index + 1)
        return readString(index)?.first
    }

    fun longField(name: String): Long? {
        val key = "\"$name\""
        val keyIndex = input.indexOf(key)
        if (keyIndex < 0) return null
        var index = skipSpace(keyIndex + key.length)
        if (input.getOrNull(index) != ':') return null
        index = skipSpace(index + 1)
        val start = index
        while (input.getOrNull(index)?.let { it.isDigit() || it == '-' } == true) index++
        return input.substring(start, index).toLongOrNull()
    }

    fun intField(name: String): Int? = longField(name)?.toInt()

    fun stringArrayField(name: String): List<String>? {
        val key = "\"$name\""
        val keyIndex = input.indexOf(key)
        if (keyIndex < 0) return null
        var index = skipSpace(keyIndex + key.length)
        if (input.getOrNull(index) != ':') return null
        index = skipSpace(index + 1)
        if (input.getOrNull(index) != '[') return null
        index++
        val result = mutableListOf<String>()
        while (true) {
            index = skipSpace(index)
            when (input.getOrNull(index)) {
                ']' -> return result
               '"' -> {
                    val (value, next) = readString(index) ?: return null
                    result += value
                    index = skipSpace(next)
                    if (input.getOrNull(index) == ',') index++
                }
                null -> return null
                else -> return null
            }
        }
    }

    fun sectionArrayField(name: String): List<MeetingSection> {
        val key = "\"$name\""
        val keyIndex = input.indexOf(key)
        if (keyIndex < 0) return emptyList()
        var index = skipSpace(keyIndex + key.length)
        if (input.getOrNull(index) != ':') return emptyList()
        index = skipSpace(index + 1)
        if (input.getOrNull(index) != '[') return emptyList()
        index++
        val result = mutableListOf<MeetingSection>()
        while (true) {
            index = skipSpace(index)
            when (input.getOrNull(index)) {
                ']' -> return result
                '{' -> {
                    val objectEnd = matchingBracket(index, '{', '}')
                    if (objectEnd < 0) return result
                    val objectText = input.substring(index, objectEnd + 1)
                    val start = CheckpointJsonParser(objectText).intField("start")
                    val subtitle = CheckpointJsonParser(objectText).stringField("subtitle")
                    if (start != null && subtitle != null) result += MeetingSection(start, subtitle)
                    index = skipSpace(objectEnd + 1)
                    if (input.getOrNull(index) == ',') index++
                }
                null -> return result
                else -> return result
            }
        }
    }

    private fun matchingBracket(start: Int, open: Char, close: Char): Int {
        var depth = 0
        var index = start
        var inString = false
        var escaped = false
        while (index < input.length) {
            val char = input[index]
            if (inString) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '"') inString = false
            } else when (char) {
                '"' -> inString = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return index
                }
            }
            index++
        }
        return -1
    }

    private fun readString(start: Int): Pair<String, Int>? {
        if (input.getOrNull(start) != '"') return null
        val result = StringBuilder()
        var index = start + 1
        while (index < input.length) {
            when (val char = input[index++]) {
                '"' -> return result.toString() to index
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
                else -> result.append(char)
            }
        }
        return null
    }

    private fun skipSpace(from: Int): Int {
        var index = from
        while (input.getOrNull(index)?.isWhitespace() == true) index++
        return index
    }
}
