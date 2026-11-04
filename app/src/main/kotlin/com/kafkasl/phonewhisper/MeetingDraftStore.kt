package com.kafkasl.phonewhisper

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MeetingDraftStore(private val cacheDir: File) {
    private val draftFile get() = File(cacheDir, "meeting_draft.json")

    fun saveDraft(projection: MeetingProjection) {
        val root = JSONObject()
        val participantsArray = JSONArray()
        for ((idx, p) in projection.participants) {
            val obj = JSONObject()
            obj.put("index", idx)
            obj.put("name", p.customName)
            participantsArray.put(obj)
        }
        root.put("participants", participantsArray)

        val turnsArray = JSONArray()
        for (turn in projection.turns) {
            val obj = JSONObject()
            obj.put("id", turn.turnId)
            obj.put("speakerIndex", turn.speakerIndex)
            obj.put("text", turn.text)
            obj.put("timestampMs", turn.timestampMs)
            turnsArray.put(obj)
        }
        root.put("turns", turnsArray)

        val tempFile = File(cacheDir, "meeting_draft.json.tmp")
        tempFile.writeText(root.toString())
        tempFile.renameTo(draftFile)
    }

    fun loadDraft(): MeetingProjection? {
        if (!draftFile.exists()) return null
        return try {
            val root = JSONObject(draftFile.readText())
            val projection = MeetingProjection()
            val participants = root.optJSONArray("participants")
            if (participants != null) {
                for (i in 0 until participants.length()) {
                    val p = participants.getJSONObject(i)
                    val name = p.optString("name")
                    if (name.isNotEmpty() && name != "null") {
                        projection.renameParticipant(p.getInt("index"), name)
                    }
                }
            }
            val turns = root.optJSONArray("turns")
            if (turns != null) {
                val list = mutableListOf<SpeakerTurn>()
                for (i in 0 until turns.length()) {
                    val t = turns.getJSONObject(i)
                    list.add(
                        SpeakerTurn(
                            turnId = t.getString("id"),
                            speakerIndex = t.getInt("speakerIndex"),
                            text = t.getString("text"),
                            timestampMs = t.getLong("timestampMs"),
                        )
                    )
                }
                projection.appendTurns(list)
            }
            projection
        } catch (_: Exception) {
            null
        }
    }

    fun clearDraft() {
        if (draftFile.exists()) draftFile.delete()
    }
}
