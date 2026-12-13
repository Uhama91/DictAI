package com.kafkasl.phonewhisper

// Modified from Phone Whisper by kafkasl for DictAI; see repository NOTICE.

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

data class DirectModelArtifact(
    val url: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String,
)

/** One gzipped file of a multi-file runtime bundle, pinned by compressed and decompressed digests. */
data class BundleFileArtifact(
    val url: String,
    val fileName: String,
    val compressedSizeBytes: Long,
    val compressedSha256: String,
    val expectedSizeBytes: Long,
    val sha256: String,
    val gzipped: Boolean = true,
)

data class Model(
    val name: String,
    val archive: String,
    val sizeMb: Int,
    val quality: String,
    val recommended: Boolean = false,
    val runtimeType: RuntimeModelType,
    val directArtifact: DirectModelArtifact? = null,
    val bundleArtifacts: List<BundleFileArtifact> = emptyList(),
) {
    val runtimeLabel: String
        get() = when (runtimeType) {
            RuntimeModelType.GGUF -> buildString {
                append("transcribe.cpp · GGUF")
                ggufQuantization(directArtifact?.fileName)?.let { append(" $it") }
            }
            RuntimeModelType.TRANSDUCER -> "sherpa-onnx · ONNX Transducer"
            RuntimeModelType.WHISPER -> "sherpa-onnx · ONNX Whisper"
            RuntimeModelType.MOONSHINE -> "sherpa-onnx · ONNX Moonshine"
            RuntimeModelType.CTC -> "sherpa-onnx · ONNX CTC"
            RuntimeModelType.TINYASR -> "tinyasr · Zipformer2"
        }
}

private fun ggufQuantization(fileName: String?): String? = fileName
    ?.let { Regex("""-(Q\d+(?:_[A-Za-z0-9]+)?)\.gguf$""", RegexOption.IGNORE_CASE).find(it) }
    ?.groupValues
    ?.get(1)
    ?.uppercase()

val MODEL_CATALOG = listOf(
    Model("Nemotron 3.5 Handy (FR/EN)", "nemotron-3.5-asr-streaming-0.6b-Q8_0",
        751, "★★★★ Français/anglais — réglage Handy", recommended = true, runtimeType = RuntimeModelType.GGUF,
        directArtifact = DirectModelArtifact(
            url = "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/6d44e540bc31b0de1dbe174a3cea87f53a7f22fb/nemotron-3.5-asr-streaming-0.6b-Q8_0.gguf",
            fileName = "nemotron-3.5-asr-streaming-0.6b-Q8_0.gguf",
            expectedSizeBytes = 751094240L,
            sha256 = "b94545b313b3223fda7b2857a52681da813935c2127643d1e9ff0c23d988089c",
        ),
    ),
    // TinyASR ships as four pinned artifacts: two language archives, the VAD and paragraph model.
    Model(
        name = "TinyASR (FR/EN)",
        archive = "tinyasr-fr-en-v8",
        sizeMb = 64,
        quality = "★★★★ Français/anglais · léger + paragraphes",
        recommended = false,
        runtimeType = RuntimeModelType.TINYASR,
        bundleArtifacts = listOf(
            BundleFileArtifact(
                url = "https://raw.githubusercontent.com/dkaraush/tinyasr/70ba462fabf7683f1da0252f8223a94396aca4f6/models/fr-de.tzf.gz",
                fileName = "fr-de.tzf",
                compressedSizeBytes = 32274593L,
                compressedSha256 = "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226",
                expectedSizeBytes = 37013290L,
                sha256 = "18d414e8063fc51930fde88790432d1072043f8a23962c494371471d3cdbb4dc",
            ),
            BundleFileArtifact(
                url = "https://raw.githubusercontent.com/dkaraush/tinyasr/70ba462fabf7683f1da0252f8223a94396aca4f6/models/en-es-it-pt.tzf.gz",
                fileName = "en-es-it-pt.tzf",
                compressedSizeBytes = 32201841L,
                compressedSha256 = "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20",
                expectedSizeBytes = 36923569L,
                sha256 = "93d31b5893148bc52012611ad0075fd84d1b51eee5b32bac8fca39fa1c8afdf3",
            ),
            BundleFileArtifact(
                url = "https://raw.githubusercontent.com/dkaraush/tinyasr/70ba462fabf7683f1da0252f8223a94396aca4f6/models/silero_vad.onnx.gz",
                fileName = "silero_vad.onnx",
                compressedSizeBytes = 1936861L,
                compressedSha256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
                expectedSizeBytes = 2204103L,
                sha256 = "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
            ),
            BundleFileArtifact(
                url = "https://raw.githubusercontent.com/dkaraush/tinyasr/70ba462fabf7683f1da0252f8223a94396aca4f6/models/tinypar.tpar.gz",
                fileName = "tinypar.tpar",
                compressedSizeBytes = 714848L,
                compressedSha256 = "e8b35212b43fd673de7fd86ced813fe44a2b126132a52b1c394d227e04917f4c",
                expectedSizeBytes = 809036L,
                sha256 = "0a1d94dd4580a67ba3a38946ff66681e2640bf02e411604410a12b6103896ac9",
            ),
        ),
    ),
    // Parakeet 0.6B v3 remains auto-detect; Nemotron receives the language per stream.
    Model("Parakeet 0.6B (FR/EN)", "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        465, "★★★★ Français/anglais", runtimeType = RuntimeModelType.TRANSDUCER),
    Model("Nemotron 3.5 Live (FR/EN)", "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11",
        453, "★★★★ Français/anglais en direct — expérimental", runtimeType = RuntimeModelType.TRANSDUCER),
    Model("Nemotron 3.5 Compact (FR/EN)", "nemotron-3.5-asr-streaming-0.6b-Q6_K",
        621, "★★★★ Français/anglais — compact", runtimeType = RuntimeModelType.GGUF,
        directArtifact = DirectModelArtifact(
            url = "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/6d44e540bc31b0de1dbe174a3cea87f53a7f22fb/nemotron-3.5-asr-streaming-0.6b-Q6_K.gguf",
            fileName = "nemotron-3.5-asr-streaming-0.6b-Q6_K.gguf",
            expectedSizeBytes = 621356512L,
            sha256 = "4ff802c6207c4a7df23242003fd2aa849a1ab02bba6bc80c3db02e7e82606c28",
        ),
    ),
)

internal fun reconciledModelId(
    selectedId: String?,
    currentModels: List<Model>,
    isInstalled: (Model) -> Boolean,
): String? {
    val selectedModel = currentModels.firstOrNull { it.archive == selectedId }
    if (selectedModel != null && isInstalled(selectedModel)) return selectedModel.archive
    return currentModels.firstOrNull(isInstalled)?.archive
}

sealed class DownloadState {
    data class Downloading(val progress: Float, val isDirect: Boolean = false) : DownloadState()
    data class Extracting(val progress: Float) : DownloadState()
    object Done : DownloadState()
    data class Error(val message: String) : DownloadState()
}

/** Maps download and extraction into one monotone 0..1 installation indicator. */
fun installationProgress(state: DownloadState): Float = when (state) {
    is DownloadState.Downloading ->
        state.progress.coerceIn(0f, 1f) * if (state.isDirect) 1f else 0.5f
    is DownloadState.Extracting -> 0.5f + state.progress.coerceIn(0f, 1f) * 0.5f
    else -> error("No installation progress for $state")
}

class WholePercentProgressPublisher(private val onProgress: (Float) -> Unit) {
    private var lastPercent = -1

    fun publish(progress: Float) {
        val bounded = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
        val percent = (bounded * 100f).toInt().coerceIn(0, 100)
        if (percent <= lastPercent) return

        lastPercent = percent
        onProgress(percent / 100f)
    }

    fun complete() = publish(1f)
}

object ModelDownloader {
    private const val TAG = "ModelDownloader"
    private const val EXTRACTION_BUFFER_SIZE = 64 * 1024
    private const val BASE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
    private val client = OkHttpClient.Builder()
        .readTimeout(60, TimeUnit.SECONDS).build()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun modelDir(ctx: Context, model: Model) =
        File(ctx.filesDir, "models/${model.archive}")

    fun isInstalled(ctx: Context, model: Model) =
        ModelStorage.isValidModelDirectory(modelDir(ctx, model), model)

    /** Repair stale or invalid model_name preferences deterministically from the catalog. */
    fun reconcileSelectedModel(ctx: Context): String? {
        val prefs = ctx.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
        val selected = prefs.getString("model_name", null)
        val fallback = reconciledModelId(selected, MODEL_CATALOG) { isInstalled(ctx, it) }
        if (fallback == selected) return fallback
        prefs.edit().apply {
            if (fallback == null) remove("model_name") else putString("model_name", fallback)
        }.apply()
        return fallback
    }

    /** Download and extract model. Callbacks fire on background thread. */
    fun download(ctx: Context, model: Model, onState: (DownloadState) -> Unit) {
        val app = ctx.applicationContext // ne pas retenir une Activity pendant un long download
        if (!inFlight.add(model.archive)) {
            onState(DownloadState.Error("Téléchargement déjà en cours."))
            return
        }
        val directArtifact = model.directArtifact
        val url = directArtifact?.url ?: "$BASE_URL/${model.archive}.tar.bz2"
        val modelsDir = File(app.filesDir, "models")
        val workspace = File(app.filesDir, "model-downloads/${model.archive}")
        val partFile = File(workspace, "${directArtifact?.fileName ?: "${model.archive}.tar.bz2"}.part")
        val archiveFile = File(workspace, "${model.archive}.tar.bz2")
        // Staging HORS de models/ → le dossier final n'apparaît qu'une fois complet et validé.
        val staging = File(workspace, "staging")
        val finalDir = File(modelsDir, model.archive)

        Thread {
            try {
                // This workspace is protected per model, so a retry can safely clear only its stale files.
                workspace.deleteRecursively()
                if (!workspace.mkdirs()) throw IOException("Impossible de préparer le stockage")
                if (model.bundleArtifacts.isNotEmpty()) {
                    downloadModelBundle(workspace, staging, finalDir, model, onState)
                } else {
                    downloadFile(url, partFile, onState, directArtifact)
                    if (directArtifact != null) {
                        if (!publishDirectArtifact(partFile, staging, finalDir, model)) {
                            throw IOException("Validation ou publication du fichier GGUF impossible")
                        }
                    } else {
                        finalizeDownload(partFile, archiveFile)
                        if (!staging.mkdirs()) throw IOException("Impossible de préparer l'extraction")
                        extractTarBz2(archiveFile, staging) { progress ->
                            onState(DownloadState.Extracting(progress))
                        }
                        val extracted = ModelStorage.extractedModelRoot(staging, model)
                            ?: throw IOException("Structure du modèle invalide")
                        if (!ModelStorage.publishValidatedModel(extracted, finalDir, model)) {
                            throw IOException("Validation ou publication du modèle impossible")
                        }
                    }
                }
                onState(DownloadState.Done)
            } catch (t: Throwable) {
                Log.e(TAG, "Installation ${model.archive} échouée", t)
                ModelStorage.removeFinalIfInvalid(finalDir, model)
                onState(DownloadState.Error("Installation du modèle impossible."))
            } finally {
                workspace.deleteRecursively()
                inFlight.remove(model.archive)
            }
        }.start()
    }

    fun delete(ctx: Context, model: Model) =
        modelDir(ctx, model).deleteRecursively()

    private fun downloadFile(
        url: String,
        partFile: File,
        onState: (DownloadState) -> Unit,
        directArtifact: DirectModelArtifact? = null,
    ) {
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Réponse vide")
            val total = body.contentLength()
            val expectedSizeBytes = directArtifact?.expectedSizeBytes
            if (expectedSizeBytes != null && total >= 0L && total != expectedSizeBytes) {
                throw IOException("Taille annoncée inattendue")
            }
            val progressTotal = expectedSizeBytes ?: total
            var downloaded = 0L
            val progressPublisher = WholePercentProgressPublisher { progress ->
                onState(downloadingState(progress, directArtifact))
            }
            progressPublisher.publish(0f)

            body.byteStream().use { src ->
                FileOutputStream(partFile).use { dst ->
                    val buf = ByteArray(16384)
                    var n: Int
                    while (src.read(buf).also { n = it } != -1) {
                        dst.write(buf, 0, n)
                        downloaded += n
                        if (progressTotal > 0L) {
                            progressPublisher.publish(directDownloadProgress(downloaded, progressTotal))
                        }
                    }
                    dst.fd.sync()
                }
            }
            if (!partFile.isFile || partFile.length() <= 0L) throw IOException("Archive absente ou vide")
            if (progressTotal >= 0L && partFile.length() != progressTotal) {
                throw IOException("Téléchargement incomplet")
            }
            progressPublisher.complete()
        }
    }

    fun directDownloadProgress(downloadedBytes: Long, expectedSizeBytes: Long): Float {
        if (expectedSizeBytes <= 0L) return 0f
        return (downloadedBytes.toDouble() / expectedSizeBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    fun downloadingState(progress: Float, directArtifact: DirectModelArtifact?): DownloadState.Downloading =
        DownloadState.Downloading(progress, isDirect = directArtifact != null)

    fun publishDirectArtifact(partFile: File, staging: File, finalDir: File, model: Model): Boolean {
        val artifact = model.directArtifact ?: return false
        if (!ModelStorage.verifyDirectArtifact(partFile, artifact)) {
            ModelStorage.removeFinalIfInvalid(finalDir, model)
            return false
        }
        if (!staging.mkdirs()) return false
        val stagedFile = File(staging, artifact.fileName)
        if (stagedFile.exists() && !stagedFile.delete()) return false
        if (!partFile.renameTo(stagedFile)) return false
        if (!ModelStorage.writeDirectIntegrityMarker(staging, stagedFile, artifact)) return false
        if (ModelStorage.publishValidatedModel(staging, finalDir, model)) return true
        ModelStorage.removeFinalIfInvalid(finalDir, model)
        return false
    }

    /** Download, verify and decompress every artifact of a multi-file bundle into staging. */
    private fun downloadModelBundle(
        workspace: File,
        staging: File,
        finalDir: File,
        model: Model,
        onState: (DownloadState) -> Unit,
    ) {
        val artifacts = model.bundleArtifacts
        val totalCompressedBytes = artifacts.sumOf { it.compressedSizeBytes }
        if (totalCompressedBytes <= 0L) throw IOException("Bundle vide")
        if (!staging.mkdirs() && !staging.isDirectory) throw IOException("Impossible de préparer le staging")

        val progressPublisher = WholePercentProgressPublisher { progress ->
            onState(DownloadState.Downloading(progress, isDirect = true))
        }
        progressPublisher.publish(0f)

        var completedCompressedBytes = 0L
        artifacts.forEach { artifact ->
            val partFile = File(workspace, "${artifact.fileName}.gz.part")
            downloadBundlePart(artifact, partFile) { downloadedBytes ->
                progressPublisher.publish(
                    directDownloadProgress(completedCompressedBytes + downloadedBytes, totalCompressedBytes),
                )
            }
            if (!ModelStorage.verifyFileSha256(
                    partFile,
                    artifact.compressedSizeBytes,
                    artifact.compressedSha256,
                )
            ) {
                throw IOException("Empreinte compressée invalide pour ${artifact.fileName}")
            }
            val stagedFile = File(staging, artifact.fileName)
            if (stagedFile.exists() && !stagedFile.delete()) throw IOException("Fichier temporaire bloqué")
            if (artifact.gzipped) {
                decompressGzip(partFile, stagedFile)
            } else if (!partFile.renameTo(stagedFile)) {
                throw IOException("Publication locale impossible")
            }
            if (!ModelStorage.verifyFileSha256(stagedFile, artifact.expectedSizeBytes, artifact.sha256)) {
                throw IOException("Empreinte décompressée invalide pour ${artifact.fileName}")
            }
            completedCompressedBytes += artifact.compressedSizeBytes
            progressPublisher.publish(
                directDownloadProgress(completedCompressedBytes, totalCompressedBytes),
            )
        }

        if (!ModelStorage.writeBundleIntegrityMarker(staging, artifacts)) {
            throw IOException("Scellement du bundle impossible")
        }
        progressPublisher.complete()
        if (!ModelStorage.publishValidatedModel(staging, finalDir, model)) {
            throw IOException("Validation ou publication du modèle impossible")
        }
    }

    private fun downloadBundlePart(
        artifact: BundleFileArtifact,
        partFile: File,
        onBytesDownloaded: (Long) -> Unit,
    ) {
        // Identity encoding keeps the compressed byte count and SHA-256 comparable to the manifest:
        // OkHttp would otherwise decompress a gzip-encoded body and drop Content-Length.
        client.newCall(
            Request.Builder()
                .url(artifact.url)
                .header("Accept-Encoding", "identity")
                .build(),
        ).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Réponse vide")
            val announced = body.contentLength()
            if (announced >= 0L && announced != artifact.compressedSizeBytes) {
                throw IOException("Taille annoncée inattendue")
            }
            var downloaded = 0L
            body.byteStream().use { src ->
                FileOutputStream(partFile).use { dst ->
                    val buf = ByteArray(16384)
                    var n: Int
                    while (src.read(buf).also { n = it } != -1) {
                        downloaded += n
                        if (downloaded > artifact.compressedSizeBytes) {
                            throw IOException("Téléchargement excédant la taille annoncée")
                        }
                        dst.write(buf, 0, n)
                        onBytesDownloaded(downloaded)
                    }
                    dst.fd.sync()
                }
            }
            if (downloaded != artifact.compressedSizeBytes) throw IOException("Téléchargement incomplet")
        }
    }

    private fun decompressGzip(source: File, target: File) {
        GZIPInputStream(FileInputStream(source)).use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, EXTRACTION_BUFFER_SIZE)
                output.fd.sync()
            }
        }
    }

    private fun finalizeDownload(partFile: File, archiveFile: File) {
        if (archiveFile.exists() && !archiveFile.delete()) throw IOException("Archive temporaire bloquée")
        if (!partFile.renameTo(archiveFile)) throw IOException("Finalisation de l'archive impossible")
    }

    /** Extract tar.bz2 to outDir. Validates paths to prevent traversal. */
    fun extractTarBz2(archive: File, outDir: File, onProgress: (Float) -> Unit = {}) {
        outDir.mkdirs()
        val totalCompressedBytes = archive.length()
        val progressPublisher = WholePercentProgressPublisher(onProgress)
        progressPublisher.publish(0f)
        CountingInputStream(FileInputStream(archive)) { consumedCompressedBytes ->
            if (totalCompressedBytes > 0) {
                progressPublisher.publish(
                    consumedCompressedBytes.toFloat() / totalCompressedBytes.toFloat()
                )
            }
        }.use { compressedInput ->
            val bzIn = BZip2CompressorInputStream(
                BufferedInputStream(compressedInput, EXTRACTION_BUFFER_SIZE)
            )
            TarArchiveInputStream(bzIn).use { tar ->
                generateSequence { tar.nextEntry }.forEach { entry ->
                    val root = outDir.canonicalFile
                    val dest = File(root, entry.name).canonicalFile
                    require(dest.path == root.path || dest.path.startsWith(root.path + File.separator)) {
                        "Path traversal: ${entry.name}"
                    }
                    if (isNonModelArtifact(entry)) return@forEach
                    if (entry.isDirectory) dest.mkdirs()
                    else {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { tar.copyTo(it, EXTRACTION_BUFFER_SIZE) }
                    }
                }
            }
        }
        progressPublisher.complete()
    }

    private fun isNonModelArtifact(entry: org.apache.commons.compress.archivers.ArchiveEntry): Boolean {
        if (entry.isDirectory) return false
        val name = entry.name.substringAfterLast('/')
        return name.startsWith("README", ignoreCase = true) || name.endsWith(".wav", ignoreCase = true)
    }

    /** Counts bytes read from the compressed archive before any buffering or decompression. */
    private class CountingInputStream(
        input: InputStream,
        private val onBytesConsumed: (Long) -> Unit,
    ) : FilterInputStream(input) {
        private var consumedBytes = 0L

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) count(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = super.read(buffer, offset, length)
            if (read > 0) count(read)
            return read
        }

        override fun skip(byteCount: Long): Long {
            val skipped = super.skip(byteCount)
            if (skipped > 0) count(skipped)
            return skipped
        }

        private fun count(amount: Int) = count(amount.toLong())

        private fun count(amount: Long) {
            consumedBytes += amount
            onBytesConsumed(consumedBytes)
        }
    }
}
