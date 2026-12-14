package com.kafkasl.phonewhisper

import android.content.Context
import java.io.File

/**
 * Optional specialist model for long-meeting structuring (`mode=segment`).
 * Thin wrapper around [LfmModelStore] pinned to the exact meeting GGUF artifact;
 * the 350M formatting model stays the lightweight fallback when this is absent.
 * The two models must never be resident simultaneously (RAM discipline is
 * enforced by `MeetingStructuringEngine`, which unloads 350M first).
 */
internal class MeetingModelStore private constructor(private val delegate: LfmModelStore) {
    constructor(context: Context) : this(
        LfmModelStore(File(context.applicationContext.noBackupFilesDir, "lfm-meeting"), ARTIFACT),
    )

    internal constructor(root: File) : this(LfmModelStore(root, ARTIFACT))

    fun installedModel(): File? = delegate.installedModel()

    fun partialSizeBytes(): Long = delegate.partialSizeBytes()

    fun download(cancellation: LfmDownloadCancellation, onState: (LfmInstallState) -> Unit) =
        delegate.download(cancellation, onState)

    fun deleteInstalled(): Boolean = delegate.deleteInstalled()

    companion object {
        const val MODEL_TITLE = "DictAI LFM2.5 1.2B Réunion (optionnel · ~696 Mo)"
        const val MODEL_FILE = "dictai-lfm2.5-1.2b-meeting-q4_0.gguf"
        const val MODEL_REVISION = "4780b04d9fc537abb4cbbf71cf4018b632385f17"
        const val EXPECTED_SIZE_BYTES = 695_755_424L
        const val MODEL_SHA256 = "edc06e0acd8d50469afec240ba24c0f3de8193b4e008913eb4fe6cd638e7e699"
        val ARTIFACT = LfmModelArtifact(
            "https://huggingface.co/Uhama/dictai-lfm2.5-1.2b-meeting-gguf/resolve/$MODEL_REVISION/$MODEL_FILE",
            MODEL_FILE,
            EXPECTED_SIZE_BYTES,
            MODEL_SHA256,
        )
    }
}
