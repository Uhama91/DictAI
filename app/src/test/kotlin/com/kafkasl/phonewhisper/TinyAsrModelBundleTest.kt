package com.kafkasl.phonewhisper

import android.content.Context
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
class TinyAsrModelBundleTest {

    @Test
    fun catalog_pins_bilingual_tinyasr_bundle_with_four_verified_artifacts() {
        val model = MODEL_CATALOG.single { it.archive == "tinyasr-fr-en-v8" }
        assertEquals("TinyASR (FR/EN)", model.name)
        assertEquals(64, model.sizeMb)
        assertFalse(model.recommended)
        assertEquals(RuntimeModelType.TINYASR, model.runtimeType)
        assertEquals("tinyasr · Zipformer2", model.runtimeLabel)
        assertEquals(4, model.bundleArtifacts.size)

        val byName = model.bundleArtifacts.associateBy { it.fileName }
        assertEquals(
            setOf("fr-de.tzf", "en-es-it-pt.tzf", "silero_vad.onnx", "tinypar.tpar"),
            byName.keys,
        )
        assertEquals(32274593L, byName.getValue("fr-de.tzf").compressedSizeBytes)
        assertEquals(37013290L, byName.getValue("fr-de.tzf").expectedSizeBytes)
        assertEquals("18d414e8063fc51930fde88790432d1072043f8a23962c494371471d3cdbb4dc", byName.getValue("fr-de.tzf").sha256)
        assertEquals(32201841L, byName.getValue("en-es-it-pt.tzf").compressedSizeBytes)
        assertEquals(36923569L, byName.getValue("en-es-it-pt.tzf").expectedSizeBytes)
        assertEquals("93d31b5893148bc52012611ad0075fd84d1b51eee5b32bac8fca39fa1c8afdf3", byName.getValue("en-es-it-pt.tzf").sha256)
        assertEquals(1936861L, byName.getValue("silero_vad.onnx").compressedSizeBytes)
        assertEquals(2204103L, byName.getValue("silero_vad.onnx").expectedSizeBytes)
        assertEquals(714848L, byName.getValue("tinypar.tpar").compressedSizeBytes)
        assertEquals(809036L, byName.getValue("tinypar.tpar").expectedSizeBytes)
    }

    @Test
    fun model_storage_inspects_tinyasr_layout_and_rejects_missing_required_files() = withTempDir { tmp ->
        val dir = File(tmp, "tinyasr").apply { mkdirs() }
        File(dir, "fr-de.tzf").writeText("fr-weights")
        File(dir, "en-es-it-pt.tzf").writeText("en-weights")
        File(dir, "silero_vad.onnx").writeText("vad-weights")
        File(dir, "tinypar.tpar").writeText("para-weights")

        val layout = ModelStorage.inspectModelDirectory(dir)
        assertNotNull(layout)
        assertEquals(RuntimeModelType.TINYASR, layout!!.type)
        assertEquals("fr-de.tzf", layout.tinyAsrFrModel?.name)
        assertEquals("en-es-it-pt.tzf", layout.tinyAsrEnModel?.name)
        assertEquals("silero_vad.onnx", layout.tinyAsrVad?.name)
        assertEquals("tinypar.tpar", layout.tinyAsrPara?.name)

        // Missing silero_vad.onnx must invalidate the layout.
        File(dir, "silero_vad.onnx").delete()
        assertNull(ModelStorage.inspectModelDirectory(dir))
    }

    @Test
    fun downloader_downloads_verifies_decompresses_and_publishes_bundle_atomically() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val server = MockWebServer()
        server.start()
        try {
            val rawContents = linkedMapOf(
                "fr-de.tzf" to "french-model-bytes-payload".repeat(20),
                "en-es-it-pt.tzf" to "english-model-bytes-payload".repeat(20),
                "silero_vad.onnx" to "silero-vad-bytes".repeat(10),
                "tinypar.tpar" to "tinypar-bytes".repeat(8),
            )
            val artifacts = rawContents.map { (name, body) ->
                val rawBytes = body.toByteArray()
                val gzBytes = gzip(rawBytes)
                server.enqueue(MockResponse().setBody(Buffer().write(gzBytes)))
                BundleFileArtifact(
                    url = server.url("/models/$name.gz").toString(),
                    fileName = name,
                    compressedSizeBytes = gzBytes.size.toLong(),
                    compressedSha256 = sha256(gzBytes),
                    expectedSizeBytes = rawBytes.size.toLong(),
                    sha256 = sha256(rawBytes),
                )
            }
            val model = Model(
                name = "TinyASR Test",
                archive = "tinyasr-test-ok-${System.nanoTime()}",
                sizeMb = 1,
                quality = "test",
                runtimeType = RuntimeModelType.TINYASR,
                bundleArtifacts = artifacts,
            )

            val done = CountDownLatch(1)
            val progressEvents = mutableListOf<Float>()
            var terminal: DownloadState? = null
            ModelDownloader.download(ctx, model) { state ->
                when (state) {
                    is DownloadState.Downloading -> progressEvents += installationProgress(state)
                    is DownloadState.Done, is DownloadState.Error -> {
                        terminal = state
                        done.countDown()
                    }
                    else -> Unit
                }
            }

            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(DownloadState.Done, terminal)
            assertTrue(ModelDownloader.isInstalled(ctx, model))
            assertTrue("Expected monotonic progress: $progressEvents", progressEvents.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(1f, progressEvents.last())

            // Tampering with a published file must fail model validation.
            val publishedFr = File(ModelDownloader.modelDir(ctx, model), "fr-de.tzf")
            publishedFr.writeText("tampered!")
            assertFalse(ModelDownloader.isInstalled(ctx, model))
            ModelDownloader.delete(ctx, model)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun downloader_rolls_back_completely_on_mid_bundle_http_or_sha_failure() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val server = MockWebServer()
        server.start()
        try {
            val frRaw = "fr-ok".toByteArray()
            val frGz = gzip(frRaw)
            val enRaw = "en-corrupt".toByteArray()
            val enGz = gzip(enRaw)
            server.enqueue(MockResponse().setBody(Buffer().write(frGz)))
            server.enqueue(MockResponse().setBody(Buffer().write(enGz)))

            val model = Model(
                name = "TinyASR Corrupt Test",
                archive = "tinyasr-test-fail-${System.nanoTime()}",
                sizeMb = 1,
                quality = "test",
                runtimeType = RuntimeModelType.TINYASR,
                bundleArtifacts = listOf(
                    BundleFileArtifact(
                        url = server.url("/fr.gz").toString(),
                        fileName = "fr-de.tzf",
                        compressedSizeBytes = frGz.size.toLong(),
                        compressedSha256 = sha256(frGz),
                        expectedSizeBytes = frRaw.size.toLong(),
                        sha256 = sha256(frRaw),
                    ),
                    BundleFileArtifact(
                        url = server.url("/en.gz").toString(),
                        fileName = "en-es-it-pt.tzf",
                        compressedSizeBytes = enGz.size.toLong(),
                        compressedSha256 = "0".repeat(64), // deliberate SHA mismatch
                        expectedSizeBytes = enRaw.size.toLong(),
                        sha256 = sha256(enRaw),
                    ),
                ),
            )

            val done = CountDownLatch(1)
            var terminal: DownloadState? = null
            ModelDownloader.download(ctx, model) { state ->
                if (state is DownloadState.Done || state is DownloadState.Error) {
                    terminal = state
                    done.countDown()
                }
            }

            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertTrue("Expected Error state, got $terminal", terminal is DownloadState.Error)
            assertFalse(ModelDownloader.isInstalled(ctx, model))
            assertFalse(ModelDownloader.modelDir(ctx, model).exists())
        } finally {
            server.shutdown()
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("tinyasr-bundle-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
