package com.kafkasl.phonewhisper

import android.content.Context
import java.io.File
import java.util.concurrent.Executors

/**
 * Pure assembly for long-meeting notes.
 *
 * Invariant: the spoken paragraphs are kept 100% verbatim — the meeting model
 * only ever contributes section subtitles (`start` + `subtitle`). The `summary`
 * field of the model JSON is intentionally discarded so no hallucinated
 * number or date can ever appear, and no HTML/XML/Markdown tag is emitted.
 */
internal object MeetingAssembler {
    private val FORBIDDEN = listOf("<p", "<br", "**", "##", "<|", "<think>", "</think>")
    private val HTML_TAG = Regex("""<\s*/?\s*(?:p|br|div|span|ul|ol|li|b|i|strong|em|h[1-6]|html|body)\b""", RegexOption.IGNORE_CASE)

    fun splitParagraphs(rawTranscript: String): List<String> =
        rawTranscript.split(Regex("\\r?\\n[ \\t]*\\r?\\n+|\\r?\\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    fun cleanSubtitle(raw: String?): String? {
        val subtitle = raw?.trim().orEmpty()
        if (subtitle.isBlank()) return null
        if (FORBIDDEN.any { it in subtitle }) return null
        if (HTML_TAG.containsMatchIn(subtitle)) return null
        return subtitle.replace(Regex("\\s+"), " ")
    }

    fun parseSegmentJson(rawOutput: String?, firstParagraph: Int, windowSize: Int): List<MeetingSection> {
        val raw = rawOutput?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val firstBrace = raw.indexOf('{')
        val lastBrace = raw.lastIndexOf('}')
        if (firstBrace < 0 || lastBrace <= firstBrace) return emptyList()
        val candidates = CheckpointJsonParser(raw.substring(firstBrace, lastBrace + 1)).sectionArrayField("sections")
        val last = firstParagraph + windowSize - 1
        val result = mutableListOf<MeetingSection>()
        var previousStart = 0
        for (candidate in candidates) {
            if (candidate.start !in firstParagraph..last) continue
            if (candidate.start == previousStart) continue
            previousStart = candidate.start
            val subtitle = cleanSubtitle(candidate.subtitle) ?: continue
            result += MeetingSection(candidate.start, subtitle)
        }
        return result.sortedBy { it.start }
    }

    fun assemble(paragraphs: List<String>, sections: List<MeetingSection>): Pair<String, String> {
        val cleanParagraphs = paragraphs.filter { it.isNotBlank() }
        if (cleanParagraphs.isEmpty()) return "Réunion" to "Réunion\n\n(Transcription brute — structure locale non appliquée.)"
        val validSections = sections
            .filter { it.start in 1..cleanParagraphs.size }
            .mapNotNull { section -> cleanSubtitle(section.subtitle)?.let { MeetingSection(section.start, it) } }
            .sortedBy { it.start }
            .distinctBy { it.start }
        if (validSections.isEmpty()) {
            val title = "Réunion"
            val body = buildString {
                append(title)
                append("\n\n")
                append(cleanParagraphs.joinToString("\n\n"))
                append("\n\n(Transcription brute — structure locale non appliquée.)")
            }
            return title to body
        }
        val noteTitle = "Réunion — ${validSections.first().subtitle}".take(MAX_TITLE_CHARS).trimEnd()
        val byStart = validSections.associateBy { it.start }
        val body = buildString {
            append(noteTitle)
            cleanParagraphs.forEachIndexed { index, paragraph ->
                val number = index + 1
                byStart[number]?.let { section ->
                    append("\n\n${validSections.indexOf(section) + 1}. ${section.subtitle}")
                }
                append("\n\n$paragraph")
            }
            append("\n\nSujets abordés :")
            validSections.forEach { section -> append("\n• ${section.subtitle}") }
            append("\n\n(Structure générée localement — à relire.)")
        }
        return noteTitle to body
    }

    const val MAX_TITLE_CHARS = 80
}

/**
 * Segments long-meeting paragraphs window by window with a dedicated
 * single-thread daemon executor.
 *
 * RAM discipline (never both resident): [LfmFormatEngine.unload] is called
 * before the meeting model is opened, and the meeting native instance is
 * closed immediately when `finalizeMeeting` finishes.
 */
internal class MeetingStructuringEngine(
    private val modelFileProvider: (Context) -> File? = { resolveModelFile(it) },
    private val nativeOpener: (File, Int, Int) -> LocalFormatNative = { file, contextSize, threads ->
        LocalFormatNative.open(file.absolutePath, contextSize = contextSize, threads = threads)
    },
    private val unload350m: () -> Unit = { LfmFormatEngine.unload() },
) {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "dictai-meeting-llm").apply { isDaemon = true }
    }

    fun segmentPendingWindowsAsync(context: Context, store: MeetingSessionStore, sessionId: String) {
        executor.execute {
            runCatching { segmentPendingWindows(context, store, sessionId, minTail = WINDOW_SIZE) }
        }
    }

    fun segmentPendingWindows(
        context: Context,
        store: MeetingSessionStore,
        sessionId: String,
        minTail: Int = WINDOW_SIZE,
    ) {
        val modelFile = modelFileProvider(context.applicationContext ?: context) ?: return
        var native: LocalFormatNative? = null
        try {
            while (true) {
                val checkpoint = store.current(sessionId) ?: return
                val paragraphs = checkpoint.paragraphs
                val first = checkpoint.lastSegmentedParagraph + 1
                val remaining = paragraphs.size - checkpoint.lastSegmentedParagraph
                if (remaining < minTail) return
                val windowEnd = minOf(paragraphs.size, checkpoint.lastSegmentedParagraph + WINDOW_SIZE)
                val windowSize = windowEnd - first + 1
                if (windowSize <= 0) return
                if (native == null) {
                    unload350m()
                    val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2).coerceAtMost(4)
                    native = nativeOpener(modelFile, CONTEXT_SIZE, threads)
                }
                val prompt = buildSegmentPrompt(paragraphs, first, windowSize)
                val raw = native.generate(
                    prompt = prompt,
                    maxTokens = MAX_TOKENS,
                    timeoutMs = GENERATION_TIMEOUT_MS,
                    onChunk = {},
                    isCancelled = { false },
                )
                val sections = MeetingAssembler.parseSegmentJson(raw, first, windowSize)
                val processedUpTo = first + STRIDE - 1
                store.recordWindowSections(sessionId, first, windowSize, sections, processedUpTo)
                if (processedUpTo >= paragraphs.size) return
            }
        } catch (_: Throwable) {
            // Structuring is best-effort: the verbatim checkpoint stays intact.
        } finally {
            runCatching { native?.close() }
        }
    }

    fun finalizeMeeting(
        context: Context,
        store: MeetingSessionStore,
        sessionId: String,
        finalParagraphs: List<String>,
    ): Pair<String, String>? {
        val appContext = context.applicationContext ?: context
        store.saveParagraphs(sessionId, finalParagraphs)
        segmentPendingWindows(appContext, store, sessionId, minTail = MIN_TAIL_PARAGRAPHS)
        val checkpoint = store.current(sessionId) ?: return null
        val (title, body) = MeetingAssembler.assemble(checkpoint.paragraphs, checkpoint.sections)
        val notes = TranscriptNotes(AndroidTranscriptNoteStorage(appContext))
        val folder = notes.ensureFolder("Réunions")
        val saved = notes.save(null, body, folderId = folder.id)
        notes.rename(saved.id, title)
        store.clearActiveDraft()
        return title to body
    }

    companion object {
        const val WINDOW_SIZE = 12
        const val STRIDE = 10
        const val MIN_TAIL_PARAGRAPHS = 3
        const val CONTEXT_SIZE = 2048
        const val MAX_TOKENS = 512
        const val GENERATION_TIMEOUT_MS = 120_000L

        fun resolveModelFile(context: Context): File? {
            val appContext = context.applicationContext ?: context
            return MeetingModelStore(appContext).installedModel()
                ?: LfmModelStore(appContext).installedModel()
        }

        internal fun sanitize(value: String): String = value
            .replace("<|", "< |")
            .replace("</transcript>", "< /transcript>", ignoreCase = true)
            .replace("<transcript>", "< transcript>", ignoreCase = true)

        fun buildSegmentPrompt(paragraphs: List<String>, firstParagraph: Int, windowSize: Int): String {
            val window = paragraphs.subList(firstParagraph - 1, (firstParagraph - 1 + windowSize).coerceAtMost(paragraphs.size))
            return buildString {
                append("<|startoftext|><|im_start|>system\n")
                append("DictAI mode=segment. Découpe les paragraphes numérotés par thématique dans un JSON {\"sections\":[{\"start\":1,\"subtitle\":\"...\",\"summary\":\"...\"}]}.")
                append("<|im_end|>\n")
                append("<|im_start|>user\n<transcript>\n")
                window.forEachIndexed { offset, paragraph ->
                    append("[P${firstParagraph + offset}] ${sanitize(paragraph)}\n")
                }
                append("</transcript><|im_end|>\n")
                append("<|im_start|>assistant\n")
            }
        }
    }
}
