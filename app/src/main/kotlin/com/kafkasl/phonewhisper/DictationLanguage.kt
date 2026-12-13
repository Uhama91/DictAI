package com.kafkasl.phonewhisper

enum class DictationLanguage(
    val preferenceValue: String,
    val nemotronLanguage: String,
    val transcribeCppLanguage: String,
    val cleanupLanguageName: String,
) {
    FRENCH("fr", "fr", "fr-FR", "français"),
    ENGLISH("en", "en", "en-US", "English");

    companion object {
        fun fromPreference(value: String?): DictationLanguage =
            entries.firstOrNull { it.preferenceValue == value } ?: FRENCH
    }
}
