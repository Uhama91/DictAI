package com.kafkasl.phonewhisper

import android.content.DialogInterface
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
class VocabularyDialogTest {

    @Test
    fun vocabulary_dialog_bounds_editor_height_and_persists_line_deletions() {
        val ctx = RuntimeEnvironment.getApplication()
        val initialLines = (1..80).map { i -> "mot$i => Mot$i" }
        Vocabulary.setRaw(ctx, initialLines.joinToString("\n"))

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val showMethod = MainActivity::class.java.getDeclaredMethod("showVocabularyDialog")
        showMethod.isAccessible = true
        showMethod.invoke(activity)

        val dialog = ShadowAlertDialog.getLatestDialog() as? AlertDialog
        assertNotNull("Vocabulary AlertDialog should be shown", dialog)

        val field = findEditText(dialog!!.window!!.decorView)
        assertNotNull("Vocabulary dialog must contain an EditText", field)
        assertTrue(
            "EditText maxLines must be bounded so Enregistrer stays visible with 80+ entries (was ${field!!.maxLines})",
            field.maxLines in 1..12,
        )
        assertTrue("EditText must allow vertical scrolling", field.isVerticalScrollBarEnabled)

        // Delete the first line and save.
        val updated = initialLines.drop(1).joinToString("\n")
        field.setText(updated)
        val saveButton = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        assertNotNull(saveButton)
        saveButton.performClick()

        val saved = Vocabulary.getRaw(ctx)
        assertFalse("Deleted entry must no longer be present", saved.contains("mot1 => Mot1"))
        assertTrue("Remaining entries must be preserved", saved.contains("mot2 => Mot2"))
        assertTrue("Last entry must be preserved", saved.contains("mot80 => Mot80"))
    }

    @Test
    fun vocabulary_dialog_allows_clearing_all_entries_and_saving() {
        val ctx = RuntimeEnvironment.getApplication()
        Vocabulary.setRaw(ctx, "didi => Dydy\ntest => Test")

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val showMethod = MainActivity::class.java.getDeclaredMethod("showVocabularyDialog")
        showMethod.isAccessible = true
        showMethod.invoke(activity)

        val dialog = ShadowAlertDialog.getLatestDialog() as AlertDialog
        val field = findEditText(dialog.window!!.decorView)!!
        field.setText("")
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()

        assertEquals("", Vocabulary.getRaw(ctx))
    }

    private fun findEditText(view: android.view.View): EditText? {
        if (view is EditText) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findEditText(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
