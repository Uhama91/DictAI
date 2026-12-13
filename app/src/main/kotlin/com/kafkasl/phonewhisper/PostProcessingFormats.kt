package com.kafkasl.phonewhisper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class PostProcessingFormat(val id: String, val name: String, val instructions: String) {
    // Indicates whether this format supplies custom or structured instructions (used by CloudCleanup; LfmFormatEngine runs on all formats including "cleanup").
    val usesLanguageModel: Boolean get() = id != "cleanup" && instructions.isNotBlank()
    val localLayoutKind: LocalLayoutKind? get() = when (id) {
        "list" -> LocalLayoutKind.LIST
        "email" -> LocalLayoutKind.EMAIL
        "corrected" -> LocalLayoutKind.TEXT
        else -> null
    }
}

internal class PostProcessingFormats(context: Context) {
    private val prefs = context.getSharedPreferences("dictai_formats", Context.MODE_PRIVATE)
    fun custom(): List<PostProcessingFormat> = runCatching {
        val array = JSONArray(prefs.getString("custom", "[]"))
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            PostProcessingFormat(item.getString("id"), item.getString("name"), item.getString("instructions"))
        }
    }.getOrDefault(emptyList())
    fun all() = builtins + custom()
    fun selected(): PostProcessingFormat {
        val id = prefs.getString("selected", null)
        return all().firstOrNull { it.id == id } ?: builtins.first()
    }
    fun select(format: PostProcessingFormat) { prefs.edit().putString("selected", format.id).apply() }
    fun save(id: String?, name: String, instructions: String) {
        require(name.isNotBlank() && name.length <= 60 && instructions.isNotBlank() && instructions.length <= 4000)
        val format = PostProcessingFormat(id ?: UUID.randomUUID().toString(), name.trim(), instructions.trim())
        write(custom().filterNot { it.id == format.id } + format)
    }
    fun delete(id: String) {
        write(custom().filterNot { it.id == id })
        if (prefs.getString("selected", null) == id) select(builtins.first())
    }
    private fun write(formats: List<PostProcessingFormat>) {
        val array = JSONArray()
        formats.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("instructions", it.instructions)) }
        prefs.edit().putString("custom", array.toString()).apply()
    }
    companion object {
        val builtins = listOf(
            PostProcessingFormat("cleanup", "Mise en forme rapide", ""),
            PostProcessingFormat("corrected", "Texte corrigé", "Correct clear spelling and agreement mistakes and remove accidental repetitions and spoken fillers. Preserve the original vocabulary, content, names, numbers and negations. Structure long prose into paragraphs by idea. Do not summarize, invent information or add email sections."),
            PostProcessingFormat("list", "Liste à puces", "Organize the dictated items as a plain-text bulleted list using •. Keep all information and do not invent items."),
            PostProcessingFormat("email", "Mail", "Format as an email. Structure the body into paragraphs by idea, with a greeting and a closing only when supported by the dictation. Correct clear spelling mistakes and accidental repetitions while preserving content, names, numbers and negations. Do not invent a recipient, sender, subject facts or signature."),
        )
    }
}
