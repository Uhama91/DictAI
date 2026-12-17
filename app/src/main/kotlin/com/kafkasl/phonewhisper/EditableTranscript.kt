package com.kafkasl.phonewhisper

/** User edits own the visible prefix; recognition may only revise the unedited continuation. */
internal class EditableTranscript {
    private var raw = emptyList<String>()
    private var protectedWords = 0
    private var edited: String? = null
    private var userEdited = false
    private var displayed = ""
    private var manualRanges = emptyList<IntRange>()

    // Anchor state for cursor-targeted insertion
    private var anchorBefore = ""
    private var anchorAfter = ""
    private var isAnchoredMid = false
    private var lastProcessedAsrLength = 0

    @Synchronized fun hasUserEdits(): Boolean = userEdited

    /** Only actual keyboard changes are exempt from explicit hesitation removal. */
    @Synchronized fun manualProtection(text: String): List<IntRange> =
        if (text == displayed) manualRanges.toList()
        else if (userEdited && text.isNotEmpty()) listOf(text.indices) else emptyList()

    @Synchronized fun clear() {
        raw = emptyList()
        protectedWords = 0
        edited = null
        userEdited = false
        displayed = ""
        manualRanges = emptyList()
        anchorBefore = ""
        anchorAfter = ""
        isAnchoredMid = false
    }

    @Synchronized fun edit(text: String, caretOffset: Int? = null) {
        trackChange(text, manual = true)
        userEdited = true
        anchor(text, caretOffset)
    }

    /** Insert a context reference without pretending it was a manual wording correction. */
    @Synchronized fun anchor(text: String, caretOffset: Int? = null) {
        trackChange(text, manual = false)
        edited = text
        protectedWords = raw.size
        if (caretOffset != null) {
            val offset = caretOffset.coerceIn(0, text.length)
            anchorBefore = text.substring(0, offset)
            anchorAfter = text.substring(offset)
            isAnchoredMid = anchorAfter.isNotEmpty()
        } else {
            anchorBefore = text
            anchorAfter = ""
            isAnchoredMid = false
        }
    }

    /** Explicitly set the insertion anchor at a raw offset in the displayed text. */
    @Synchronized fun setInsertionAnchor(rawOffset: Int) {
        val offset = rawOffset.coerceIn(0, displayed.length)
        anchorBefore = displayed.substring(0, offset)
        anchorAfter = displayed.substring(offset)
        protectedWords = raw.size
        isAnchoredMid = anchorAfter.isNotEmpty()
    }

    /** Move the anchor to the end of the text, freezing the current segment. */
    @Synchronized fun moveAnchorToEnd() {
        anchorBefore = displayed
        anchorAfter = ""
        protectedWords = Int.MAX_VALUE
        isAnchoredMid = false
        lastProcessedAsrLength = raw.joinToString(" ").length
    }

    @Synchronized fun isAnchoredMidText(): Boolean = isAnchoredMid

    // Align the recognizer's words, not vocabulary output: a two-word alias can become one name.
    // Transform only the unedited continuation so a user's manual prefix is never rewritten.
    @Synchronized fun update(text: String, language: DictationLanguage = DictationLanguage.FRENCH,
        protectedTerms: List<String> = emptyList(), transform: (String) -> String = { it }): String {
        val matches = Regex("\\S+").findAll(text).toList()
        val next = matches.map { it.value }
        if (edited == null) {
            raw = next
            edited = text
            return SpeechCapitalization.normalize(transform(text), language = language, protectedTerms = protectedTerms)
                .also { displayed = it }
        }
        protectedWords = mapBoundary(raw, next, protectedWords)
        raw = next
        val prefix = edited.orEmpty()
        val tail = SpeechCapitalization.normalize(
            transform(matches.getOrNull(protectedWords)?.range?.first?.let { text.substring(it) }.orEmpty()),
            after = prefix, language = language, protectedTerms = protectedTerms,
        )
        if (tail.isEmpty()) return prefix.also { displayed = it }
        val sentenceStart = prefix.trimEnd().lastOrNull() in listOf('.', '!', '?', '…') || prefix.endsWith('\n')
        val continuation = if (sentenceStart) tail.replaceFirstChar { it.titlecase() } else tail
        return (prefix + (if (prefix.isEmpty() || prefix.last().isWhitespace()) "" else " ") + continuation)
            .also { displayed = it }
    }

    /** Update returning both the text and the caret offset at the end of the inserted segment. */
    @Synchronized fun updateWithCaret(text: String, language: DictationLanguage = DictationLanguage.FRENCH,
        protectedTerms: List<String> = emptyList(), transform: (String) -> String = { it }): UpdateResult {
        val matches = Regex("\\S+").findAll(text).toList()
        val next = matches.map { it.value }
        if (edited == null) {
            raw = next
            val normalized = SpeechCapitalization.normalize(transform(text), language = language, protectedTerms = protectedTerms)
                .also { displayed = it }
            return UpdateResult(normalized, normalized.length)
        }

        // If not anchored mid-text (anchor at end), delegate to update() for proper ASR streaming
        if (!isAnchoredMid) {
            // Reset protectedWords to avoid Int.MAX_VALUE issues in mapBoundary
            protectedWords = raw.size
            val updated = update(text, language, protectedTerms, transform)
            displayed = updated
            val caretOffset = displayed.length
            return UpdateResult(displayed, caretOffset)
        }

        // Anchored mid-text: use existing anchor logic
        protectedWords = mapBoundary(raw, next, protectedWords)
        // Do not update raw: it should only track ASR words, not user insertions
        val prefix = anchorBefore
        val after = anchorAfter

        val tailText = matches.getOrNull(protectedWords)?.range?.first?.let { text.substring(it) }.orEmpty()
        val tail = SpeechCapitalization.normalize(
            transform(tailText),
            after = prefix, language = language, protectedTerms = protectedTerms,
        )
        if (tail.isEmpty()) {
            displayed = prefix + after
            return UpdateResult(displayed, prefix.length)
        }
        val sentenceStart = prefix.trimEnd().lastOrNull() in listOf('.', '!', '?', '…') || prefix.endsWith('\n')
        val continuation = if (sentenceStart) tail.replaceFirstChar { it.titlecase() } else tail

        // Space before if needed
        val beforeSpace = if (prefix.isEmpty() || prefix.last().isWhitespace()) "" else " "
        // Space after if needed: don't add if 'after' already starts with whitespace or punctuation
        val afterSpace = if (after.isEmpty()) "" else
            if (after.first().isWhitespace() || after.first() in ".!?;:,)]»…") "" else " "

        displayed = prefix + beforeSpace + continuation + afterSpace + after
        val caretOffset = (prefix + beforeSpace + continuation + afterSpace).length
        return UpdateResult(displayed, caretOffset)
    }

    /** A manually written draft remains publishable when the recognizer returns no speech. */
    @Synchronized fun resolveFinal(recognized: String?, language: DictationLanguage = DictationLanguage.FRENCH,
        protectedTerms: List<String> = emptyList(), transform: (String) -> String = { it }): String? {
        if (recognized.isNullOrBlank()) return edited?.also { displayed = it }
        if (isAnchoredMid) {
            // Use anchor logic for mid-text insertion finalization
            val matches = Regex("\\S+").findAll(recognized!!).toList()
            val next = matches.map { it.value }
            protectedWords = mapBoundary(raw, next, protectedWords)
            // Do not update raw: it should only track ASR words
            val prefix = anchorBefore
            val after = anchorAfter
            val tailText = matches.getOrNull(protectedWords)?.range?.first?.let { recognized.substring(it) }.orEmpty()
            val tail = SpeechCapitalization.normalize(
                transform(tailText),
                after = prefix, language = language, protectedTerms = protectedTerms,
            )
            if (tail.isEmpty()) {
                displayed = prefix + after
                return displayed
            }
            val sentenceStart = prefix.trimEnd().lastOrNull() in listOf('.', '!', '?', '…') || prefix.endsWith('\n')
            val continuation = if (sentenceStart) tail.replaceFirstChar { it.titlecase() } else tail
            val beforeSpace = if (prefix.isEmpty() || prefix.last().isWhitespace()) "" else " "
            val afterSpace = if (after.isEmpty()) "" else
                if (after.first().isWhitespace() || after.first() in ".!?;:,)]»…") "" else " "
            displayed = prefix + beforeSpace + continuation + afterSpace + after
            return displayed
        }
        return update(recognized, language, protectedTerms, transform)
    }

    private fun trackChange(next: String, manual: Boolean) {
        if (next == displayed) return
        val prefix = displayed.commonPrefixWith(next).length
        val suffix = displayed.drop(prefix).commonSuffixWith(next.drop(prefix)).length
        val oldEnd = displayed.length - suffix
        val newEnd = next.length - suffix
        val shift = newEnd - oldEnd
        val overlapsManual = manualRanges.any { it.first < oldEnd && it.last >= prefix }
        val ranges = mutableListOf<IntRange>()
        for (range in manualRanges) {
            if (range.first < prefix) ranges.add(range.first..minOf(range.last, prefix - 1))
            if (range.last >= oldEnd) ranges.add(maxOf(range.first, oldEnd) + shift..range.last + shift)
        }
        if (manual || overlapsManual) {
            var start = prefix
            var end = newEnd
            // Editing one letter protects the resulting word, including delete-then-type.
            fun wordChar(c: Char) = c.isLetterOrDigit() || Character.getType(c) == Character.NON_SPACING_MARK.toInt()
            while (start > 0 && wordChar(next[start - 1])) start--
            while (end < next.length && wordChar(next[end])) end++
            if (start < end) ranges.add(start until end)
        }
        manualRanges = ranges.filter { !it.isEmpty() && it.first >= 0 && it.last < next.length }
            .sortedBy { it.first }.fold(mutableListOf()) { merged, range ->
                if (merged.isNotEmpty() && range.first <= merged.last().last + 1)
                    merged[merged.lastIndex] = merged.last().first..maxOf(merged.last().last, range.last)
                else merged.add(range)
                merged
            }
        displayed = next
    }

    /** Align ASR revisions, including inserted/deleted words, without counting user-added words. */
    private fun mapBoundary(old: List<String>, next: List<String>, boundary: Int): Int {
        var common = 0
        while (common < minOf(old.size, next.size) && old[common] == next[common]) common++
        if (boundary <= common) return boundary
        val a = old.drop(common)
        val b = next.drop(common)
        // Cap pathological complete rewrites: retain the edited prefix and a conservative boundary.
        if (a.size.toLong() * b.size > 1_000_000) return minOf(boundary, next.size)
        val costs = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.size downTo 0) for (j in b.size downTo 0) {
            costs[i][j] = when {
                i == a.size -> b.size - j
                j == b.size -> a.size - i
                else -> minOf(costs[i + 1][j + 1] + if (a[i] == b[j]) 0 else 1,
                    costs[i + 1][j] + 1, costs[i][j + 1] + 1)
            }
        }
        var i = 0; var j = 0
        while (i < boundary - common) {
            when {
                j == b.size -> i++
                costs[i][j] == costs[i + 1][j + 1] + if (a[i] == b[j]) 0 else 1 -> { i++; j++ }
                costs[i][j] == costs[i + 1][j] + 1 -> i++
                else -> j++
            }
        }
        return common + j
    }

    data class UpdateResult(val text: String, val caretOffset: Int)
}