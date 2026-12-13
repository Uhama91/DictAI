package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Test

class TinyAsrEventReducerTest {

    @Test
    fun commit_and_partial_events_produce_committed_tentative_and_full_text() {
        val reducer = TinyAsrEventReducer()

        val first = reducer.applyEventsJson(
            """
            [
              {"type":"partial","open":[{"text":"Bonjour","start":0.10,"end":0.40}],"tail":[{"text":"le","start":0.40,"end":0.55},{"text":"monde","start":0.55,"end":0.80}]}
            ]
            """.trimIndent(),
        )
        assertEquals("", first.committed)
        assertEquals("Bonjour le monde", first.tentative)
        assertEquals("Bonjour le monde", first.full)

        val second = reducer.applyEventsJson(
            """
            [
              {"type":"commit","words":[{"text":"Bonjour,","start":0.10,"end":0.45},{"text":"comment","start":0.50,"end":0.85}]},
              {"type":"partial","open":[{"text":"allez-vous","start":0.90,"end":1.20}],"tail":[{"text":"aujourd'hui","start":1.20,"end":1.50}]}
            ]
            """.trimIndent(),
        )
        assertEquals("Bonjour, comment", second.committed)
        assertEquals(" allez-vous aujourd'hui", second.tentative)
        assertEquals("Bonjour, comment allez-vous aujourd'hui", second.full)
    }

    @Test
    fun replace_event_from_tinypar_replaces_committed_words_with_paragraphs_without_spurious_spaces() {
        val reducer = TinyAsrEventReducer()

        reducer.applyEventsJson(
            """
            [
              {"type":"commit","words":[{"text":"Première","start":0.0,"end":0.4},{"text":"phrase.","start":0.4,"end":0.9}]},
              {"type":"partial","open":[{"text":"Deuxième","start":1.0,"end":1.3}],"tail":[]}
            ]
            """.trimIndent(),
        )

        val finalSnapshot = reducer.applyEventsJson(
            """
            [
              {"type":"replace","words":[
                {"text":"Première","start":0.0,"end":0.4},
                {"text":"phrase.","start":0.4,"end":0.9},
                {"text":"\n\n","start":0.9,"end":0.9,"join":true},
                {"text":"Deuxième","start":1.0,"end":1.3},
                {"text":"paragraphe.","start":1.3,"end":1.8}
              ]}
            ]
            """.trimIndent(),
        )

        assertEquals("Première phrase.\n\nDeuxième paragraphe.", finalSnapshot.committed)
        assertEquals("", finalSnapshot.tentative)
        assertEquals("Première phrase.\n\nDeuxième paragraphe.", finalSnapshot.full)
    }

    @Test
    fun join_true_attaches_without_leading_space_and_preserves_ellipsis_and_unicode_escapes() {
        val reducer = TinyAsrEventReducer()

        val snapshot = reducer.applyEventsJson(
            """
            [
              {"type":"language","lang":"fr"},
              {"type":"commit","words":[
                {"text":"L'","start":0.0,"end":0.1},
                {"text":"\u00e9cole","start":0.1,"end":0.4,"join":true},
                {"text":"continue...","start":0.5,"end":0.9}
              ]},
              {"type":"eou","at":0.95,"p":0.32}
            ]
            """.trimIndent(),
        )

        assertEquals("L'école continue...", snapshot.committed)
        assertEquals("", snapshot.tentative)
        assertEquals("L'école continue...", snapshot.full)
    }

    @Test
    fun empty_or_malformed_json_keeps_last_valid_snapshot_without_throwing() {
        val reducer = TinyAsrEventReducer()

        val initial = reducer.applyEventsJson("")
        assertEquals(LiveStreamingTranscriber.TextSnapshot("", "", ""), initial)

        val valid = reducer.applyEventsJson(
            """[{"type":"commit","words":[{"text":"Salut.","start":0.0,"end":0.3}]}]""",
        )
        assertEquals("Salut.", valid.full)

        val afterBad = reducer.applyEventsJson("{not valid json")
        assertEquals(valid, afterBad)
    }
}
