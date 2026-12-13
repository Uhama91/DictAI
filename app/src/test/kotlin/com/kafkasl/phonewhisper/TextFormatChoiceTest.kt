package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class TextFormatChoiceTest {
    @Test fun builtinsAreExactlyNormalListAndEmail() {
        assertEquals(listOf("normal", "list", "email"), PostProcessingFormats.builtins.map { it.id })
        assertEquals("Normal", PostProcessingFormats.normal.name)
        assertEquals("", PostProcessingFormats.normal.instructions)
        assertEquals("Liste à puces", PostProcessingFormats.list.name)
        assertEquals("Mail", PostProcessingFormats.email.name)
        assertTrue(PostProcessingFormats.builtins.all { it.isBuiltin })
    }

    @Test fun onlyListAndEmailUseTheLanguageModelAndALayout() {
        assertFalse(PostProcessingFormats.normal.usesLanguageModel)
        assertNull(PostProcessingFormats.normal.localLayoutKind)
        assertTrue(PostProcessingFormats.list.usesLanguageModel)
        assertEquals(LocalLayoutKind.LIST, PostProcessingFormats.list.localLayoutKind)
        assertTrue(PostProcessingFormats.email.usesLanguageModel)
        assertEquals(LocalLayoutKind.EMAIL, PostProcessingFormats.email.localLayoutKind)
    }

    @Test fun legacySelectionsResolveSilentlyToNormal() {
        assertEquals(PostProcessingFormats.normal, PostProcessingFormats.resolveBuiltIn("cleanup"))
        assertEquals(PostProcessingFormats.normal, PostProcessingFormats.resolveBuiltIn("corrected"))
        assertEquals(PostProcessingFormats.normal, PostProcessingFormats.resolveBuiltIn("550e8400-e29b-41d4-a716-446655440000"))
        assertEquals(PostProcessingFormats.normal, PostProcessingFormats.resolveBuiltIn(null))
        assertEquals(PostProcessingFormats.list, PostProcessingFormats.resolveBuiltIn("list"))
        assertEquals(PostProcessingFormats.email, PostProcessingFormats.resolveBuiltIn("email"))
    }
}
