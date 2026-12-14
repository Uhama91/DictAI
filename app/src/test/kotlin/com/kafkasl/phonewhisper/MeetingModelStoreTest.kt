package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingModelStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pinnedMeetingArtifactMatchesExactSpec() {
        assertEquals("dictai-lfm2.5-1.2b-meeting-q4_0.gguf", MeetingModelStore.MODEL_FILE)
        assertEquals("4780b04d9fc537abb4cbbf71cf4018b632385f17", MeetingModelStore.MODEL_REVISION)
        assertEquals(695_755_424L, MeetingModelStore.EXPECTED_SIZE_BYTES)
        assertEquals(
            "edc06e0acd8d50469afec240ba24c0f3de8193b4e008913eb4fe6cd638e7e699",
            MeetingModelStore.MODEL_SHA256,
        )
        assertEquals(MeetingModelStore.MODEL_FILE, MeetingModelStore.ARTIFACT.fileName)
        assertEquals(MeetingModelStore.EXPECTED_SIZE_BYTES, MeetingModelStore.ARTIFACT.sizeBytes)
        assertEquals(MeetingModelStore.MODEL_SHA256, MeetingModelStore.ARTIFACT.sha256)
        assertEquals(
            "https://huggingface.co/Uhama/dictai-lfm2.5-1.2b-meeting-gguf/resolve/4780b04d9fc537abb4cbbf71cf4018b632385f17/dictai-lfm2.5-1.2b-meeting-q4_0.gguf",
            MeetingModelStore.ARTIFACT.url,
        )
        assertEquals("DictAI LFM2.5 1.2B Réunion (optionnel · ~696 Mo)", MeetingModelStore.MODEL_TITLE)
    }

    @Test fun emptyStoreReportsNoInstalledModelAndZeroPartial() {
        val store = MeetingModelStore(temp.newFolder())
        assertNull(store.installedModel())
        assertEquals(0L, store.partialSizeBytes())
    }

    @Test fun meetingStoreAnd350mKeepDistinctRootsAndArtifacts() {
        assertTrue(MeetingModelStore.ARTIFACT.sha256 != LfmModelStore.ARTIFACT.sha256)
        assertTrue(MeetingModelStore.MODEL_FILE != LfmModelStore.MODEL_FILE)
        assertEquals(listOf("normal", "list", "email"), PostProcessingFormats.builtins.map { it.id })
    }
}
