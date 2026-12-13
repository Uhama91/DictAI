package com.kafkasl.phonewhisper

import android.content.Context

internal data class PostProcessingFormat(val id: String, val name: String, val instructions: String, val isBuiltin: Boolean = true) {
    val usesLanguageModel: Boolean get() = id == "list" || id == "email"
    val localLayoutKind: LocalLayoutKind? get() = when (id) { "list" -> LocalLayoutKind.LIST; "email" -> LocalLayoutKind.EMAIL; else -> null }
}

internal class PostProcessingFormats(context: Context) {
    private val prefs = context.getSharedPreferences("dictai_formats", Context.MODE_PRIVATE)
    fun all(): List<PostProcessingFormat> = builtins
    fun selected(): PostProcessingFormat = resolveBuiltIn(prefs.getString("selected", null))
    fun select(format: PostProcessingFormat) { prefs.edit().putString("selected", format.id).apply() }

    companion object {
        val normal = PostProcessingFormat(id = "normal", name = "Normal", instructions = "", isBuiltin = true)
        val list = PostProcessingFormat(id = "list", name = "Liste à puces", instructions = "Organise les éléments dictés en liste à puces commençant par « • » (une puce par élément distinct), sans inventer d’élément ni ajouter de titre.", isBuiltin = true)
        val email = PostProcessingFormat(id = "email", name = "Mail", instructions = "Mets en forme en e-mail structuré (salutation, corps en paragraphes par idée, formule de politesse uniquement si présente dans la dictée), sans inventer de destinataire, d’expéditeur, d’objet ni de signature.", isBuiltin = true)
        val builtins = listOf(normal, list, email)
        fun resolveBuiltIn(id: String?): PostProcessingFormat = builtins.firstOrNull { it.id == id } ?: normal
    }
}
