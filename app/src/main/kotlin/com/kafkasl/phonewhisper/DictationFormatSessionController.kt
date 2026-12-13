package com.kafkasl.phonewhisper

import java.util.concurrent.atomic.AtomicReference

/**
 * One-shot session for the next dictation format.
 *
 * Starts in [PostProcessingFormats.normal]. Selecting a format that requires the local
 * language model ([PostProcessingFormat.usesLanguageModel]) while LFM3 is not installed
 * returns [SelectionResult.RequiresModelDownload] and leaves [Normal] active. Consuming the
 * mode for a dictation via [takeModeForDictation], or calling [resetAfterDictation], always
 * returns the session to [PostProcessingFormats.normal]. All operations are lock-free and
 * safe to call from any thread.
 */
internal class DictationFormatSessionController {

    sealed interface SelectionResult {
        data class Applied(val format: PostProcessingFormat) : SelectionResult
        data object RequiresModelDownload : SelectionResult
    }

    private val current = AtomicReference(PostProcessingFormats.normal)

    fun currentMode(): PostProcessingFormat = current.get()

    fun select(format: PostProcessingFormat, isLfmInstalled: Boolean): SelectionResult {
        if (format.id == "normal") {
            current.set(PostProcessingFormats.normal)
            return SelectionResult.Applied(PostProcessingFormats.normal)
        }
        if (!isLfmInstalled) {
            current.set(PostProcessingFormats.normal)
            return SelectionResult.RequiresModelDownload
        }
        current.set(format)
        return SelectionResult.Applied(format)
    }

    fun takeModeForDictation(): PostProcessingFormat =
        current.getAndSet(PostProcessingFormats.normal)

    fun resetAfterDictation() {
        current.set(PostProcessingFormats.normal)
    }
}
