package com.kafkasl.phonewhisper

/** User edits own the visible prefix; recognition may only revise the unedited continuation. */
internal class EditableTranscript {
    private var raw = emptyList<String>()
    private var protectedWords = 0
    private var edited: String? = null
    private var userEdited = false
    private var displayed = ""
    private var manualRanges = emptyList<IntRange>()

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
    }

    @Synchronized fun edit(text: String) {
        trackChange(text, manual = true)
        userEdited = true
        anchor(text)
    }

    /** Insert a context reference without pretending it was a manual wording correction. */
    @Synchronized fun anchor(text: String) {
        trackChange(text, manual = false)
        edited = text
        protectedWords = raw.size
    }

    // Align the recognizer's words, not vocabulary output: a two-word alias can become one name.
    // Transform only the unedited continuation so a user's manual prefix is never rewritten.
    @Synchronized fun update(text: String, language: DictationLanguage = DictationLanguage.FRENCH,
        protectedTerms: List<String> = emptyList(), transform: (String) -> String = { it }): String {
        val matches = Regex("\\S+").findAll(text).toList()
        val next = matches.map { it.value }
        if (edited == null) {
            raw = next
            return SpeechCapitalization.normalize(transform(text), language = language, protectedTerms = protectedTerms)
                .also { displayed = it }
        }
        protectedWords = mapBoundary(raw, next, protectedWords) ?: return displayed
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

    /** A manually written draft remains publishable when the recognizer returns no speech. */
    @Synchronized fun resolveFinal(recognized: String?, language: DictationLanguage = DictationLanguage.FRENCH,
        protectedTerms: List<String> = emptyList(), transform: (String) -> String = { it }): String? =
        if (recognized.isNullOrBlank()) edited?.also { displayed = it }
        else update(recognized, language, protectedTerms, transform)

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
    private fun mapBoundary(old: List<String>, next: List<String>, boundary: Int): Int? {
        fun word(value: String) = value.trim { !it.isLetterOrDigit() }.replace('’', '\'').lowercase(java.util.Locale.ROOT)
        val previous = old.map(::word)
        val incoming = next.map(::word)
        var common = 0
        while (common < minOf(previous.size, incoming.size) && previous[common] == incoming[common]) common++
        if (boundary <= common) return boundary
        val a = previous.drop(common)
        val b = incoming.drop(common)
        // An ambiguous complete rewrite must not resurrect words removed by the user.
        if (a.size.toLong() * b.size > 1_000_000) return null
        val costs = Array(a.size + 1) { IntArray(b.size + 1) }
        val matched = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.size downTo 0) for (j in b.size downTo 0) {
            costs[i][j] = when {
                i == a.size -> b.size - j
                j == b.size -> a.size - i
                else -> {
                    val same = a[i] == b[j]
                    var bestCost = costs[i + 1][j + 1] + if (same) 0 else 1
                    var bestMatches = matched[i + 1][j + 1] + if (same) 1 else 0
                    fun consider(cost: Int, matches: Int) {
                        if (cost < bestCost || cost == bestCost && matches > bestMatches) {
                            bestCost = cost; bestMatches = matches
                        }
                    }
                    consider(costs[i + 1][j] + 1, matched[i + 1][j])
                    consider(costs[i][j + 1] + 1, matched[i][j + 1])
                    matched[i][j] = bestMatches
                    bestCost
                }
            }
        }
        var i = 0; var j = 0; var edits = 0; var matches = common
        while (i < boundary - common) {
            when {
                j == b.size -> { i++; edits++ }
                costs[i][j] == costs[i + 1][j + 1] + (if (a[i] == b[j]) 0 else 1) &&
                    matched[i][j] == matched[i + 1][j + 1] + (if (a[i] == b[j]) 1 else 0) -> {
                    if (a[i] == b[j]) matches++ else edits++
                    i++; j++
                }
                costs[i][j] == costs[i + 1][j] + 1 && matched[i][j] == matched[i + 1][j] -> { i++; edits++ }
                else -> { j++; edits++ }
            }
        }
        if (edits > maxOf(1, boundary / 2) || matches == 0 && !(boundary == 1 && edited?.isNotEmpty() == true)) return null
        return common + j
    }
}
