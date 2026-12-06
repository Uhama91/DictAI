package com.kafkasl.phonewhisper

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "fr-rFR-xhdpi")
class VocabularyEntriesAndActivityTest {

    @Test fun `parse preserves both replacement rules and standalone terms in order`() {
        val raw = "Dydy\n\ndidi => Dydy\n  dicta => DictAI  \n"
        val entries = VocabularyEntries.parse(raw)
        assertEquals(3, entries.size)
        assertEquals("Dydy", entries[0].source)
        assertNull(entries[0].target)
        assertEquals("didi", entries[1].source)
        assertEquals("Dydy", entries[1].target)
        assertEquals("dicta", entries[2].source)
        assertEquals("DictAI", entries[2].target)
    }

    @Test fun `addLine rejects blanks and duplicates while preserving order`() {
        val base = "Dydy\ndidi => Dydy"
        assertEquals(base, VocabularyEntries.addLine(base, "   "))
        assertEquals(base, VocabularyEntries.addLine(base, "DIDI => dydy"))
        assertEquals("$base\npoco => Poco F7", VocabularyEntries.addLine(base, " poco => Poco F7 "))
    }

    @Test fun `removeLine and updateLine target the exact line including the very last of 120 entries`() {
        val raw = (1..120).joinToString("\n") { "mot$it => Terme$it" }
        val parsed = VocabularyEntries.parse(raw)
        assertEquals(120, parsed.size)
        val last = parsed.last()
        assertEquals("mot120", last.source)
        assertEquals("Terme120", last.target)

        val updated = VocabularyEntries.updateLine(raw, last.lineIndex, "mot120 => Final120")
        assertEquals("Final120", VocabularyEntries.parse(updated).last().target)

        val removed = VocabularyEntries.removeLine(updated, last.lineIndex)
        val afterRemove = VocabularyEntries.parse(removed)
        assertEquals(119, afterRemove.size)
        assertEquals("Terme119", afterRemove.last().target)
    }

    @Test fun `filter matches case-insensitively on source and target`() {
        val entries = VocabularyEntries.parse("didi => Dydy\nxiaomi => Poco F7\nPad 7")
        assertEquals(1, VocabularyEntries.filter(entries, "POCO").size)
        assertEquals(1, VocabularyEntries.filter(entries, "pad").size)
        assertEquals(3, VocabularyEntries.filter(entries, "   ").size)
    }

    @Test fun `VocabularyActivity exposes all 100 entries in a scrollable RecyclerView and reaches the last item`() {
        val context = RuntimeEnvironment.getApplication()
        val raw = (1..100).joinToString("\n") { "terme$it => Valeur$it" }
        Vocabulary.setRaw(context, raw)

        val controller = Robolectric.buildActivity(VocabularyActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val recycler = descendants(root).filterIsInstance<RecyclerView>().firstOrNull()
            assertNotNull("VocabularyActivity must render entries inside a RecyclerView", recycler)
            assertEquals(100, recycler!!.adapter?.itemCount)
            assertFalse("RecyclerView must allow scrolling past bottom padding", recycler.clipToPadding)
            assertTrue("RecyclerView must have comfortable bottom padding", recycler.paddingBottom >= 48)

            // Search for the very last entry and verify it becomes visible immediately.
            val searchField = descendants(root).filterIsInstance<EditText>()
                .first { it.hint?.toString()?.contains("Rechercher", ignoreCase = true) == true }
            searchField.setText("Valeur100")
            assertEquals(1, recycler.adapter?.itemCount)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
