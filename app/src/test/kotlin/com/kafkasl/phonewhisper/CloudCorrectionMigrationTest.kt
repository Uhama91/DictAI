package com.kafkasl.phonewhisper

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudCorrectionMigrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("whisperpin", Context.MODE_PRIVATE)

    @Test fun localChoicePersistsDurablyWithoutChangingVoiceOrVocabulary() {
        preferences.edit().putString("formatting_engine", "local").putBoolean("cloud_cleanup_enabled", false)
            .putString("dictation_language", "en").putString("vocab_raw", "didi => Dydy")
            .putString("cloud_cleanup_model", "mistral-small-3-2").commit()
        val settings = PersistencePrefs(context)
        assertEquals("local", settings.formattingEngine)
        assertEquals("local", preferences.getString("formatting_engine", null))
        assertFalse(preferences.getBoolean("cloud_cleanup_enabled", false))
        assertEquals("local", PersistencePrefs(context).formattingEngine)
        assertEquals("en", preferences.getString("dictation_language", null))
        assertEquals("didi => Dydy", preferences.getString("vocab_raw", null))
        assertEquals("mistral-small-3-2", settings.cloudModel().preferenceValue)
    }

    @Test fun existingOffLocalAndCloudChoicesSurviveReload() {
        for (value in listOf("off", "local", "cloud")) {
            preferences.edit().putString("formatting_engine", value)
                .putBoolean("cloud_cleanup_enabled", value == "cloud").commit()
            assertEquals(value, PersistencePrefs(context).formattingEngine)
        }
        preferences.edit().remove("formatting_engine").putBoolean("cloud_cleanup_enabled", false).commit()
        assertEquals("off", PersistencePrefs(context).formattingEngine)
        preferences.edit().remove("formatting_engine").putBoolean("cloud_cleanup_enabled", true).commit()
        assertEquals("cloud", PersistencePrefs(context).formattingEngine)
    }

    @Test fun activeFormatSelectionPersistsAndFallsBackCleanly() {
        val formats = PostProcessingFormats(context)
        val customId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        formats.save(customId, "Historique", "Structurer par thèmes sans inventer.")
        for (id in listOf("cleanup", "corrected", "list", "email", customId)) {
            context.getSharedPreferences("dictai_formats", Context.MODE_PRIVATE).edit().putString("selected", id).commit()
            assertEquals(id, PostProcessingFormats(context).selected().id)
        }
        formats.delete(customId)
        assertEquals("cleanup", PostProcessingFormats(context).selected().id)
        context.getSharedPreferences("dictai_formats", Context.MODE_PRIVATE).edit().putString("selected", "unknown-id").commit()
        assertEquals("cleanup", PostProcessingFormats(context).selected().id)
    }

    @Test fun formattingSettingsExposeLocalModeAndModelScreens() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
            .create(Bundle().apply { putString("main_screen", "FORMATTING") })
        try {
            val texts = descendants(controller.get().findViewById(android.R.id.content))
                .filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(texts.any { it == "Correction du texte" })
            assertTrue(texts.any { it == "Correction IA" })
            assertTrue(texts.any { it == "Mode actif" })
            assertTrue(texts.any { it == "Modèle local (LFM3 1.7B)" })
            assertTrue(texts.any { it == "Modèle cloud" })
            assertTrue(texts.any { it == "Clé OpenRouter" })
            assertFalse(texts.any { it.contains("Gemma") })
        } finally { controller.destroy() }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
