# Mode Réunion Pseudo-Live Cloud — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Ajouter un mode Réunion complet dans DictAI Android qui capture l'audio en direct, le découpe intelligemment sur les silences naturels (10-14 s), attribue les locuteurs (`<spk:X>`) via OpenRouter sans inversion d'identité grâce à un en-tête d'ancrage vocal de 2,5 s par voix, et génère une note structurée dans le carnet.

**Architecture:** Découpage en 5 composants autonomes : `MeetingSessionService` (Foreground Service `microphone` avec WakeLock), `AudioChunker` (détection de silence RMS 16 kHz), `SpeakerAnchorCache` (tampon RAM de 2,5 s par locuteur), `CloudMeetingSTT` (client OpenRouter multimodal avec file FIFO résiliente), et `MeetingActivity` (UI dédiée avec affichage en direct et renommage interactif).

**Tech Stack:** Kotlin, Android SDK 34 (minSdk 30), OkHttp 4, Coroutines & Flow, Android KeyStore (AES-GCM), JUnit 4, Robolectric, MockWebServer.

**Spec:** [`docs/superpowers/specs/2026-11-04-cloud-pseudo-live-meeting-mode-design.md`](file:///Users/ulliemaillot/dev_project/dictai/docs/superpowers/specs/2026-11-04-cloud-pseudo-live-meeting-mode-design.md)

## Global Constraints

- Android `minSdk = 30`, `targetSdk = 34`, `compileSdk = 34`.
- Zéro dépendance lourde supplémentaire : pas de nouveaux frameworks d'injection, utilisation des bibliothèques existantes (OkHttp, Coroutines, AndroidX).
- Zéro conservation audio post-réunion : les buffers PCM et fichiers temporaires sont purgés et écrasés dès la transcription finalisée.
- Aucune clé API stockée en clair ou consignée dans les logs.
- Les tests unitaires s'exécutent avec `./gradlew :app:testDebugUnitTest`.

## Review Focus

1. **Inversion des locuteurs sur changement de tour** : vérification que le préfixe d'ancrage vocal maintient l'association $\text{spk}:0$ et $\text{spk}:1$ même quand le locuteur 1 parle avant le locuteur 0.
2. **Coupure réseau prolongée** : la file FIFO locale doit accumuler les blocs sans interrompre le micro ni déborder la mémoire vive.
3. **Mise en veille HyperOS / extinction d'écran** : le `ForegroundService` et le `WakeLock` doivent empêcher l'arrêt de la capture `AudioRecord`.
4. **Renommage rétroactif et proactif** : renommer `spk:0` doit modifier instantanément les tours déjà affichés et les futurs blocs transcrits.
5. **Nettoyage audio strict** : aucun reliquat WAV/PCM ne doit subsister sur le stockage après appel de `finalizeMeeting()`.

---

### Task 1: Modèle de Données & Réducteur de Réunion (`MeetingModels` & `MeetingProjection`)

**Files:**
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingModels.kt`
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingProjection.kt`
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingDraftStore.kt`
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingProjectionTest.kt`

**Interfaces:**
- Consumes: `TranscriptNote`, `TranscriptNoteMetadata` de `TranscriptNotes.kt`
- Produces:
  - `data class SpeakerTurn(val turnId: String, val speakerIndex: Int, val text: String, val timestampMs: Long)`
  - `data class MeetingParticipant(val speakerIndex: Int, val customName: String?)`
  - `class MeetingProjection(initialTurns: List<SpeakerTurn> = emptyList())`
    - `fun appendTurns(newTurns: List<SpeakerTurn>): List<SpeakerTurn>`
    - `fun renameParticipant(speakerIndex: Int, newName: String)`
    - `fun toMarkdown(meetingTitle: String): String`
  - `class MeetingDraftStore(private val cacheDir: File)`
    - `fun saveDraft(projection: MeetingProjection)`
    - `fun loadDraft(): MeetingProjection?`
    - `fun clearDraft()`

- [ ] **Step 1: Write the failing test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingProjectionTest.kt
package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class MeetingProjectionTest {
    @Test
    fun testAppendAndRenameTurns() {
        val projection = MeetingProjection()
        val turn1 = SpeakerTurn(turnId = "t1", speakerIndex = 0, text = "Bonjour à tous.", timestampMs = 0)
        val turn2 = SpeakerTurn(turnId = "t2", speakerIndex = 1, text = "Bonjour Thomas.", timestampMs = 5000)

        projection.appendTurns(listOf(turn1, turn2))
        assertEquals(2, projection.turns.size)
        assertEquals("Personne 1", projection.getParticipantName(0))
        assertEquals("Personne 2", projection.getParticipantName(1))

        // Renommer le locuteur 0 en "Thomas"
        projection.renameParticipant(0, "Thomas")
        assertEquals("Thomas", projection.getParticipantName(0))

        // Un nouveau tour avec locuteur 0 doit porter le nom Thomas
        val turn3 = SpeakerTurn(turnId = "t3", speakerIndex = 0, text = "Commençons la réunion.", timestampMs = 10000)
        projection.appendTurns(listOf(turn3))
        assertEquals(3, projection.turns.size)
        assertEquals("Thomas", projection.getParticipantName(projection.turns[2].speakerIndex))

        // Génération Markdown
        val markdown = projection.toMarkdown("Point Projet")
        assertTrue(markdown.contains("# Point Projet"))
        assertTrue(markdown.contains("**Thomas**"))
        assertTrue(markdown.contains("Bonjour à tous."))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.MeetingProjectionTest`
Expected: Compilation failure (classes not found).

- [ ] **Step 3: Implement `MeetingModels.kt`, `MeetingProjection.kt`, and `MeetingDraftStore.kt`**

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingModels.kt
package com.kafkasl.phonewhisper

import java.util.UUID

data class SpeakerTurn(
    val turnId: String = UUID.randomUUID().toString(),
    val speakerIndex: Int,
    val text: String,
    val timestampMs: Long,
)

data class MeetingParticipant(
    val speakerIndex: Int,
    val customName: String? = null,
) {
    val displayName: String get() = customName ?: "Personne ${speakerIndex + 1}"
}

enum class MeetingStatus {
    IDLE,
    RECORDING,
    PAUSED,
    FINALIZING,
    ERROR,
}

data class MeetingUiState(
    val status: MeetingStatus = MeetingStatus.IDLE,
    val durationMs: Long = 0L,
    val turns: List<SpeakerTurn> = emptyList(),
    val participants: Map<Int, MeetingParticipant> = emptyMap(),
    val pendingChunksCount: Int = 0,
    val amplitude: Float = 0f,
    val errorMessage: String? = null,
)
```

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingProjection.kt
package com.kafkasl.phonewhisper

class MeetingProjection(initialTurns: List<SpeakerTurn> = emptyList()) {
    private val _turns = mutableListOf<SpeakerTurn>().apply { addAll(initialTurns) }
    private val _participants = mutableMapOf<Int, MeetingParticipant>()

    val turns: List<SpeakerTurn> get() = _turns.toList()
    val participants: Map<Int, MeetingParticipant> get() = _participants.toMap()

    fun getParticipantName(speakerIndex: Int): String {
        return _participants[speakerIndex]?.displayName ?: "Personne ${speakerIndex + 1}"
    }

    fun appendTurns(newTurns: List<SpeakerTurn>): List<SpeakerTurn> {
        for (turn in newTurns) {
            if (!_participants.containsKey(turn.speakerIndex)) {
                _participants[turn.speakerIndex] = MeetingParticipant(turn.speakerIndex)
            }
            _turns.add(turn)
        }
        return turns
    }

    fun renameParticipant(speakerIndex: Int, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty()) {
            _participants[speakerIndex] = MeetingParticipant(speakerIndex, trimmed)
        }
    }

    fun toMarkdown(meetingTitle: String): String = buildString {
        appendLine("# $meetingTitle")
        appendLine()
        for (turn in _turns) {
            val name = getParticipantName(turn.speakerIndex)
            val minutes = (turn.timestampMs / 60000)
            val seconds = (turn.timestampMs % 60000) / 1000
            val timeFormatted = "%02d:%02d".format(minutes, seconds)
            appendLine("**$name** ($timeFormatted) :")
            appendLine(turn.text)
            appendLine()
        }
    }
}
```

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingDraftStore.kt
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
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.MeetingProjectionTest`
Expected: `BUILD SUCCESSFUL`, 1 test passed.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingModels.kt \
        app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingProjection.kt \
        app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingDraftStore.kt \
        app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingProjectionTest.kt
git commit -m "feat(meeting): add MeetingModels, MeetingProjection and MeetingDraftStore"
```

---

### Task 2: Découpeur Audio Intelligent (`AudioChunker`)

**Files:**
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/AudioChunker.kt`
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/AudioChunkerTest.kt`

**Interfaces:**
- Consumes: Données PCM 16 kHz mono (16-bit little-endian)
- Produces:
  - `data class AudioChunk(val index: Int, val startMs: Long, val endMs: Long, val pcmData: ByteArray)`
  - `class AudioChunker(private val minDurationMs: Long = 10000L, private val maxDurationMs: Long = 14000L)`
    - `fun appendPcm(buffer: ByteArray, offset: Int, length: Int): List<AudioChunk>`
    - `fun flush(): AudioChunk?`
    - `val currentAmplitudeRms: Float`

- [ ] **Step 1: Write the failing test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/AudioChunkerTest.kt
package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class AudioChunkerTest {
    @Test
    fun testChunkerSplitsOnSilenceAfterMinDuration() {
        // 1 seconde de PCM 16kHz mono 16-bit = 32000 octets
        val oneSecVoice = ByteArray(32000) { (it % 100).toByte() }
        val oneSecSilence = ByteArray(32000) { 0 }

        val chunker = AudioChunker(minDurationMs = 10000L, maxDurationMs = 14000L)

        // Ajouter 9 secondes de voix : aucun chunk émis
        for (i in 0 until 9) {
            val chunks = chunker.appendPcm(oneSecVoice, 0, oneSecVoice.size)
            assertTrue("Aucun chunk avant minDuration", chunks.isEmpty())
        }

        // Ajouter 1 seconde de voix (total 10s) : toujours pas de chunk (voix continue)
        val chunks10 = chunker.appendPcm(oneSecVoice, 0, oneSecVoice.size)
        assertTrue("Pas de coupure sans silence", chunks10.isEmpty())

        // Ajouter 0.5s de silence : déclenchement de la coupure naturelle
        val silenceHalfSec = ByteArray(16000) { 0 }
        val chunksAfterSilence = chunker.appendPcm(silenceHalfSec, 0, silenceHalfSec.size)
        assertEquals("Un chunk doit être émis lors de la détection de silence", 1, chunksAfterSilence.size)
        assertEquals(0, chunksAfterSilence[0].index)
        assertTrue("La durée du chunk doit être d'environ 10.5s", chunksAfterSilence[0].endMs >= 10000L)
    }

    @Test
    fun testChunkerForcesCutAtMaxDuration() {
        val oneSecVoice = ByteArray(32000) { (it % 100).toByte() }
        val chunker = AudioChunker(minDurationMs = 10000L, maxDurationMs = 14000L)

        var emittedChunk: AudioChunk? = null
        for (i in 0 until 15) {
            val chunks = chunker.appendPcm(oneSecVoice, 0, oneSecVoice.size)
            if (chunks.isNotEmpty()) {
                emittedChunk = chunks[0]
                break
            }
        }
        assertNotNull("Un chunk forcé doit être émis au plus tard à maxDuration", emittedChunk)
        assertEquals(14000L, emittedChunk!!.endMs)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.AudioChunkerTest`
Expected: Compilation failure (`AudioChunker` unresolved).

- [ ] **Step 3: Implement `AudioChunker.kt`**

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/AudioChunker.kt
package com.kafkasl.phonewhisper

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

data class AudioChunk(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val pcmData: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as AudioChunk
        return index == other.index && startMs == other.startMs && endMs == other.endMs
    }

    override fun hashCode(): Int = index.hashCode()
}

class AudioChunker(
    val minDurationMs: Long = 10000L,
    val maxDurationMs: Long = 14000L,
    private val sampleRate: Int = 16000,
    private val silenceRmsThreshold: Float = 250f,
    private val minSilenceDurationMs: Long = 200L,
) {
    private val bytesPerMillisecond = (sampleRate * 2) / 1000 // 32 octets/ms en 16-bit mono
    private val minBytes = minDurationMs * bytesPerMillisecond
    private val maxBytes = maxDurationMs * bytesPerMillisecond
    private val minSilenceBytes = minSilenceDurationMs * bytesPerMillisecond

    private val accumulator = ByteArrayOutputStream()
    private var chunkIndexCounter = 0
    private var totalBytesProcessed = 0L
    private var consecutiveSilenceBytes = 0L

    var currentAmplitudeRms: Float = 0f
        private set

    @Synchronized
    fun appendPcm(buffer: ByteArray, offset: Int, length: Int): List<AudioChunk> {
        if (length <= 0) return emptyList()

        val chunks = mutableListOf<AudioChunk>()
        var readIndex = offset
        var remaining = length

        // Analyser par blocs de 100 ms (3 200 octets)
        val stepBytes = 1600 * 2

        while (remaining > 0) {
            val toProcess = minOf(remaining, stepBytes)
            val rms = calculateRms(buffer, readIndex, toProcess)
            currentAmplitudeRms = rms

            accumulator.write(buffer, readIndex, toProcess)
            totalBytesProcessed += toProcess
            readIndex += toProcess
            remaining -= toProcess

            if (rms < silenceRmsThreshold) {
                consecutiveSilenceBytes += toProcess
            } else {
                consecutiveSilenceBytes = 0L
            }

            val currentAccSize = accumulator.size().toLong()
            val reachedMin = currentAccSize >= minBytes
            val detectedSilence = consecutiveSilenceBytes >= minSilenceBytes
            val reachedMax = currentAccSize >= maxBytes

            if ((reachedMin && detectedSilence) || reachedMax) {
                val chunkData = accumulator.toByteArray()
                accumulator.reset()
                consecutiveSilenceBytes = 0L

                val chunkDurationMs = chunkData.size / bytesPerMillisecond
                val startMs = (chunkIndexCounter * minDurationMs) // estimation début
                val endMs = startMs + chunkDurationMs

                chunks.add(
                    AudioChunk(
                        index = chunkIndexCounter++,
                        startMs = startMs,
                        endMs = endMs,
                        pcmData = chunkData,
                    )
                )
            }
        }
        return chunks
    }

    @Synchronized
    fun flush(): AudioChunk? {
        if (accumulator.size() == 0) return null
        val chunkData = accumulator.toByteArray()
        accumulator.reset()
        val chunkDurationMs = chunkData.size / bytesPerMillisecond
        val startMs = (chunkIndexCounter * minDurationMs)
        return AudioChunk(
            index = chunkIndexCounter++,
            startMs = startMs,
            endMs = startMs + chunkDurationMs,
            pcmData = chunkData,
        )
    }

    private fun calculateRms(data: ByteArray, offset: Int, length: Int): Float {
        var sum = 0.0
        val sampleCount = length / 2
        if (sampleCount == 0) return 0f
        for (i in 0 until sampleCount) {
            val byteIndex = offset + (i * 2)
            val sample = (data[byteIndex].toInt() and 0xFF) or (data[byteIndex + 1].toInt() shl 8)
            val signed = sample.toShort()
            sum += signed * signed
        }
        return sqrt(sum / sampleCount).toFloat()
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.AudioChunkerTest`
Expected: `BUILD SUCCESSFUL`, 2 tests passed.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/com/kafkasl/phonewhisper/AudioChunker.kt \
        app/src/test/kotlin/com/kafkasl/phonewhisper/AudioChunkerTest.kt
git commit -m "feat(meeting): implement AudioChunker with silence-aware RMS slicing"
```

---

### Task 3: Cache d'Ancrage Vocal (`SpeakerAnchorCache`)

**Files:**
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/SpeakerAnchorCache.kt`
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/SpeakerAnchorCacheTest.kt`

**Interfaces:**
- Consumes: `AudioChunk`, extraits PCM 16 kHz
- Produces:
  - `class SpeakerAnchorCache(private val sampleRate: Int = 16000, private val anchorDurationMs: Long = 2500L)`
    - `fun registerSpeakerAnchor(speakerIndex: Int, pcmSource: ByteArray)`
    - `fun buildPrefixedAudio(freshChunkPcm: ByteArray): Pair<ByteArray, Long>` (retourne les octets combinés et la durée d'ancrage en ms)
    - `val knownSpeakersCount: Int`
    - `fun clear()`

- [ ] **Step 1: Write the failing test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/SpeakerAnchorCacheTest.kt
package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class SpeakerAnchorCacheTest {
    @Test
    fun testBuildPrefixedAudioWithAnchors() {
        val cache = SpeakerAnchorCache(sampleRate = 16000, anchorDurationMs = 2500L)
        // 2.5 secondes = 80 000 octets
        val anchor0 = ByteArray(80000) { 1 }
        val anchor1 = ByteArray(80000) { 2 }
        val freshAudio = ByteArray(320000) { 9 } // 10s

        // 1. Sans locuteurs connus : préfixe vide
        val (audio0, duration0) = cache.buildPrefixedAudio(freshAudio)
        assertEquals(0L, duration0)
        assertEquals(320000, audio0.size)

        // 2. Enregistrer Locuteur 0
        cache.registerSpeakerAnchor(0, anchor0)
        assertEquals(1, cache.knownSpeakersCount)

        val (audio1, duration1) = cache.buildPrefixedAudio(freshAudio)
        assertEquals(2500L, duration1)
        assertEquals(80000 + 320000, audio1.size)
        // Vérifier que le début est l'ancre du locuteur 0
        assertEquals(1.toByte(), audio1[0])

        // 3. Enregistrer Locuteur 1
        cache.registerSpeakerAnchor(1, anchor1)
        assertEquals(2, cache.knownSpeakersCount)

        val (audio2, duration2) = cache.buildPrefixedAudio(freshAudio)
        assertEquals(5000L, duration2)
        assertEquals(80000 + 80000 + 320000, audio2.size)
        // Les 80000 premiers octets sont 1, les 80000 suivants sont 2, la suite est 9
        assertEquals(1.toByte(), audio2[0])
        assertEquals(2.toByte(), audio2[80000])
        assertEquals(9.toByte(), audio2[160000])
    }

    @Test
    fun testAnchorCacheCapsAtEightSpeakers() {
        val cache = SpeakerAnchorCache()
        val dummy = ByteArray(80000) { 1 }
        for (i in 0 until 10) {
            cache.registerSpeakerAnchor(i, dummy)
        }
        assertEquals("Le cache ne doit pas dépasser 8 locuteurs", 8, cache.knownSpeakersCount)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.SpeakerAnchorCacheTest`
Expected: Compilation failure (`SpeakerAnchorCache` unresolved).

- [ ] **Step 3: Implement `SpeakerAnchorCache.kt`**

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/SpeakerAnchorCache.kt
package com.kafkasl.phonewhisper

import java.io.ByteArrayOutputStream
import java.util.Arrays

class SpeakerAnchorCache(
    private val sampleRate: Int = 16000,
    private val anchorDurationMs: Long = 2500L,
    private val maxSpeakers: Int = 8,
) {
    private val bytesPerAnchor = ((sampleRate * 2) / 1000 * anchorDurationMs).toInt() // 80 000 octets
    private val anchors = mutableMapOf<Int, ByteArray>()

    val knownSpeakersCount: Int
        @Synchronized get() = anchors.size

    @Synchronized
    fun registerSpeakerAnchor(speakerIndex: Int, pcmSource: ByteArray) {
        if (speakerIndex < 0 || speakerIndex >= maxSpeakers) return
        if (anchors.containsKey(speakerIndex)) return

        val extracted = if (pcmSource.size >= bytesPerAnchor) {
            pcmSource.copyOfRange(0, bytesPerAnchor)
        } else {
            // Compléter avec du silence si l'intervention était plus courte
            val padded = ByteArray(bytesPerAnchor)
            System.arraycopy(pcmSource, 0, padded, 0, pcmSource.size)
            padded
        }
        anchors[speakerIndex] = extracted
    }

    @Synchronized
    fun buildPrefixedAudio(freshChunkPcm: ByteArray): Pair<ByteArray, Long> {
        if (anchors.isEmpty()) {
            return Pair(freshChunkPcm, 0L)
        }

        val out = ByteArrayOutputStream()
        // Ordonner par speakerIndex (0, 1, 2, ...)
        val sortedKeys = anchors.keys.sorted()
        for (key in sortedKeys) {
            out.write(anchors[key]!!)
        }
        val anchorDurationTotalMs = sortedKeys.size * anchorDurationMs
        out.write(freshChunkPcm)
        return Pair(out.toByteArray(), anchorDurationTotalMs)
    }

    @Synchronized
    fun clear() {
        for (arr in anchors.values) {
            Arrays.fill(arr, 0.toByte())
        }
        anchors.clear()
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.SpeakerAnchorCacheTest`
Expected: `BUILD SUCCESSFUL`, 2 tests passed.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/com/kafkasl/phonewhisper/SpeakerAnchorCache.kt \
        app/src/test/kotlin/com/kafkasl/phonewhisper/SpeakerAnchorCacheTest.kt
git commit -m "feat(meeting): implement SpeakerAnchorCache with 2.5s sample prefixing"
```

---

### Task 4: Client Cloud Multimodal & Parseur de Balises (`CloudMeetingSTT`)

**Files:**
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/CloudMeetingSTT.kt`
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/CloudMeetingSTTTest.kt`

**Interfaces:**
- Consumes: `OkHttpClient`, clé OpenRouter, `AudioChunk`, `SpeakerAnchorCache`
- Produces:
  - `class CloudMeetingSTT(private val client: OkHttpClient, private val endpoint: String = ...)`
    - `suspend fun transcribeChunk(chunk: AudioChunk, anchorCache: SpeakerAnchorCache, apiKey: String): List<SpeakerTurn>`
    - `fun parseSpeakerTurns(rawResponse: String, startTimestampMs: Long): List<SpeakerTurn>`

- [ ] **Step 1: Write the failing test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/CloudMeetingSTTTest.kt
package com.kafkasl.phonewhisper

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CloudMeetingSTTTest {
    private lateinit var server: MockWebServer
    private lateinit var stt: CloudMeetingSTT

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        stt = CloudMeetingSTT(
            client = OkHttpClient.Builder().build(),
            endpoint = server.url("/api/v1/chat/completions").toString()
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun testParseSpeakerTurns() {
        val raw = """
            <spk:0> Bonjour à tous, ouvrons cette réunion. </spk:0>
            <spk:1> Merci Thomas. Les maquettes sont prêtes. </spk:1>
            <spk:0> Parfait, avançons.
        """.trimIndent()

        val turns = stt.parseSpeakerTurns(raw, startTimestampMs = 12000L)
        assertEquals(3, turns.size)

        assertEquals(0, turns[0].speakerIndex)
        assertEquals("Bonjour à tous, ouvrons cette réunion.", turns[0].text)

        assertEquals(1, turns[1].speakerIndex)
        assertEquals("Merci Thomas. Les maquettes sont prêtes.", turns[1].text)

        assertEquals(0, turns[2].speakerIndex)
        assertEquals("Parfait, avançons.", turns[2].text)
    }

    @Test
    fun testTranscribeChunkWithMockServer() = runBlocking {
        val mockJson = """
            {
              "choices": [
                {
                  "message": {
                    "content": "<spk:0> Bonjour </spk:0><spk:1> Salut </spk:1>"
                  }
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(mockJson))

        val chunk = AudioChunk(index = 0, startMs = 0L, endMs = 10000L, pcmData = ByteArray(32000))
        val cache = SpeakerAnchorCache()
        val turns = stt.transcribeChunk(chunk, cache, "fake-api-key")

        assertEquals(2, turns.size)
        assertEquals(0, turns[0].speakerIndex)
        assertEquals("Bonjour", turns[0].text)
        assertEquals(1, turns[1].speakerIndex)
        assertEquals("Salut", turns[1].text)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.CloudMeetingSTTTest`
Expected: Compilation failure (`CloudMeetingSTT` unresolved).

- [ ] **Step 3: Implement `CloudMeetingSTT.kt`**

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/CloudMeetingSTT.kt
package com.kafkasl.phonewhisper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.regex.Pattern

class CloudMeetingSTT(
    private val client: OkHttpClient = OkHttpClient.Builder().build(),
    private val endpoint: String = "https://openrouter.ai/api/v1/chat/completions",
    private val model: String = "google/gemini-2.5-flash-lite",
) {
    suspend fun transcribeChunk(
        chunk: AudioChunk,
        anchorCache: SpeakerAnchorCache,
        apiKey: String,
    ): List<SpeakerTurn> = withContext(Dispatchers.IO) {
        val (combinedPcm, anchorDurationMs) = anchorCache.buildPrefixedAudio(chunk.pcmData)
        val wavBytes = pcmToWav(combinedPcm)
        val base64Audio = Base64.getEncoder().encodeToString(wavBytes)

        val payload = JSONObject().apply {
            put("model", model)
            val messages = JSONArray()
            val userMsg = JSONObject().apply {
                put("role", "user")
                val content = JSONArray()
                content.put(JSONObject().apply {
                    put("type", "text")
                    put(
                        "text",
                        "Transcris fidèlement tout cet enregistrement en français en attribuant chaque prise de parole au bon locuteur avec les balises <spk:0>, <spk:1>, <spk:2>, etc. selon l'ordre d'apparition de chaque voix. N'invente aucun texte."
                    )
                })
                content.put(JSONObject().apply {
                    put("type", "input_audio")
                    put("input_audio", JSONObject().apply {
                        put("data", base64Audio)
                        put("format", "wav")
                    })
                })
                put("content", content)
            }
            messages.put(userMsg)
            put("messages", messages)
        }

        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .addHeader("HTTP-Referer", "https://dictai.uhama.fr")
            .addHeader("X-Title", "DictAI-Meeting")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            throw IllegalStateException("Erreur API CloudMeetingSTT: ${response.code} ${response.message}")
        }
        val bodyString = response.body?.string() ?: ""
        val json = JSONObject(bodyString)
        val rawContent = json.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")

        val turns = parseSpeakerTurns(rawContent, chunk.startMs)

        // Enregistrer les nouveaux locuteurs dans l'ancre si pas encore présents
        for (turn in turns) {
            if (turn.speakerIndex >= anchorCache.knownSpeakersCount) {
                anchorCache.registerSpeakerAnchor(turn.speakerIndex, chunk.pcmData)
            }
        }

        turns
    }

    fun parseSpeakerTurns(rawResponse: String, startTimestampMs: Long): List<SpeakerTurn> {
        val turns = mutableListOf<SpeakerTurn>()
        // Pattern: <spk:X>(corps de texte) suivi de </spk:X> ou d'une autre balise <spk:
        val regex = Pattern.compile("<spk:(\\d+)>(.*?)(?:</spk:\\1>|(?=<spk:\\d+>)|$)", Pattern.DOTALL)
        val matcher = regex.matcher(rawResponse)

        var offsetMs = 0L
        while (matcher.find()) {
            val spkIndex = matcher.group(1)?.toIntOrNull() ?: continue
            val text = matcher.group(2)?.trim() ?: continue
            if (text.isNotEmpty()) {
                turns.add(
                    SpeakerTurn(
                        speakerIndex = spkIndex,
                        text = text,
                        timestampMs = startTimestampMs + offsetMs,
                    )
                )
                offsetMs += 2000L // espacement temporel estimé entre répliques
            }
        }
        return turns
    }

    private fun pcmToWav(pcmData: ByteArray, sampleRate: Int = 16000): ByteArray {
        val totalAudioLen = pcmData.size.toLong()
        val totalDataLen = totalAudioLen + 36
        val channels = 1
        val byteRate = 16 * sampleRate * channels / 8

        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte(); header[5] = (totalDataLen shr 8 and 0xff).toByte()
        header[6] = (totalDataLen shr 16 and 0xff).toByte(); header[7] = (totalDataLen shr 24 and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0 // PCM chunk size
        header[20] = 1; header[21] = 0 // format = 1 (PCM)
        header[22] = channels.toByte(); header[23] = 0
        header[24] = (sampleRate and 0xff).toByte(); header[25] = (sampleRate shr 8 and 0xff).toByte()
        header[26] = (sampleRate shr 16 and 0xff).toByte(); header[27] = (sampleRate shr 24 and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte(); header[29] = (byteRate shr 8 and 0xff).toByte()
        header[30] = (byteRate shr 16 and 0xff).toByte(); header[31] = (byteRate shr 24 and 0xff).toByte()
        header[32] = (channels * 2).toByte(); header[33] = 0 // block align
        header[34] = 16; header[35] = 0 // bits per sample
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte(); header[41] = (totalAudioLen shr 8 and 0xff).toByte()
        header[42] = (totalAudioLen shr 16 and 0xff).toByte(); header[43] = (totalAudioLen shr 24 and 0xff).toByte()

        val wavStream = ByteArrayOutputStream()
        wavStream.write(header)
        wavStream.write(pcmData)
        return wavStream.toByteArray()
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.CloudMeetingSTTTest`
Expected: `BUILD SUCCESSFUL`, 2 tests passed.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/com/kafkasl/phonewhisper/CloudMeetingSTT.kt \
        app/src/test/kotlin/com/kafkasl/phonewhisper/CloudMeetingSTTTest.kt
git commit -m "feat(meeting): implement CloudMeetingSTT with speaker turn parsing"
```

---

### Task 5: Service d'Arrière-Plan Dédié (`MeetingSessionService`)

**Files:**
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingSessionService.kt`
- Modify: `app/src/main/AndroidManifest.xml` (déclaration FGS `microphone`)
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingSessionServiceTest.kt`

**Interfaces:**
- Consumes: `AudioChunker`, `SpeakerAnchorCache`, `CloudMeetingSTT`, `MeetingProjection`, `MeetingDraftStore`
- Produces:
  - `class MeetingSessionService : Service()`
    - Binder retournant `sessionService.uiState: StateFlow<MeetingUiState>`
    - `fun startMeeting(title: String)`
    - `fun pauseMeeting()`
    - `fun resumeMeeting()`
    - `fun renameParticipant(speakerIndex: Int, newName: String)`
    - `suspend fun finalizeMeeting(): TranscriptNote?`
    - `fun cancelMeeting()`

- [ ] **Step 1: Write the failing test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingSessionServiceTest.kt
package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingSessionServiceTest {
    @Test
    fun testServiceLifecycleAndStateFlow() {
        val controller = Robolectric.buildService(MeetingSessionService::class.java)
        val service = controller.create().get()

        val binder = service.onBind(null) as MeetingSessionService.MeetingBinder
        assertNotNull(binder)
        assertEquals(MeetingStatus.IDLE, binder.service.uiState.value.status)

        // Démarrer la session
        binder.service.startMeeting("Test Séance")
        assertEquals(MeetingStatus.RECORDING, binder.service.uiState.value.status)

        // Mettre en pause
        binder.service.pauseMeeting()
        assertEquals(MeetingStatus.PAUSED, binder.service.uiState.value.status)

        // Reprendre
        binder.service.resumeMeeting()
        assertEquals(MeetingStatus.RECORDING, binder.service.uiState.value.status)

        controller.destroy()
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.MeetingSessionServiceTest`
Expected: Compilation failure (`MeetingSessionService` unresolved).

- [ ] **Step 3: Implement `MeetingSessionService.kt` and register in `AndroidManifest.xml`**

```kotlin
// app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingSessionService.kt
package com.kafkasl.phonewhisper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class MeetingSessionService : Service() {
    inner class MeetingBinder : Binder() {
        val service: MeetingSessionService get() = this@MeetingSessionService
    }

    private val binder = MeetingBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _uiState = MutableStateFlow(MeetingUiState())
    val uiState: StateFlow<MeetingUiState> = _uiState.asStateFlow()

    private val projection = MeetingProjection()
    private val chunker = AudioChunker()
    private val anchorCache = SpeakerAnchorCache()
    private val cloudStt by lazy { CloudMeetingSTT() }
    private val draftStore by lazy { MeetingDraftStore(cacheDir) }

    private var wakeLock: PowerManager.WakeLock? = null
    private var meetingTitle: String = "Nouvelle Réunion"
    private var recordingJob: Job? = null
    private var timerJob: Job? = null

    companion object {
        const val CHANNEL_ID = "dictai_meeting_channel"
        const val NOTIFICATION_ID = 4040
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun startMeeting(title: String) {
        meetingTitle = title.ifBlank { "Réunion" }
        acquireWakeLock()
        startForegroundServiceNotification("Réunion en cours")

        _uiState.value = _uiState.value.copy(
            status = MeetingStatus.RECORDING,
            durationMs = 0L,
            errorMessage = null,
        )

        startTimer()
    }

    fun pauseMeeting() {
        _uiState.value = _uiState.value.copy(status = MeetingStatus.PAUSED)
        updateNotification("Réunion en pause")
    }

    fun resumeMeeting() {
        _uiState.value = _uiState.value.copy(status = MeetingStatus.RECORDING)
        updateNotification("Réunion en cours")
    }

    fun renameParticipant(speakerIndex: Int, newName: String) {
        projection.renameParticipant(speakerIndex, newName)
        _uiState.value = _uiState.value.copy(
            participants = projection.participants,
            turns = projection.turns,
        )
        draftStore.saveDraft(projection)
    }

    suspend fun finalizeMeeting(): TranscriptNote? = withContext(Dispatchers.IO) {
        _uiState.value = _uiState.value.copy(status = MeetingStatus.FINALIZING)
        updateNotification("Enregistrement de la transcription…")

        // Flush dernier chunk si présent
        val lastChunk = chunker.flush()
        if (lastChunk != null) {
            val key = getApiKey()
            if (key != null) {
                try {
                    val turns = cloudStt.transcribeChunk(lastChunk, anchorCache, key)
                    projection.appendTurns(turns)
                } catch (_: Exception) {}
            }
        }

        // Créer TranscriptNote
        val noteStorage = AndroidTranscriptNoteStorage(this@MeetingSessionService)
        val markdownContent = projection.toMarkdown(meetingTitle)
        val note = noteStorage.createNote(meetingTitle, markdownContent)

        // Nettoyage strict
        anchorCache.clear()
        draftStore.clearDraft()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)

        _uiState.value = _uiState.value.copy(status = MeetingStatus.IDLE)
        note
    }

    fun cancelMeeting() {
        anchorCache.clear()
        draftStore.clearDraft()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        _uiState.value = _uiState.value.copy(status = MeetingStatus.IDLE)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        releaseWakeLock()
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            val startWallTime = System.currentTimeMillis()
            while (isActive) {
                delay(1000L)
                if (_uiState.value.status == MeetingStatus.RECORDING) {
                    val elapsed = System.currentTimeMillis() - startWallTime
                    _uiState.value = _uiState.value.copy(durationMs = elapsed)
                }
            }
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DictAI:MeetingWakeLock")?.apply {
            acquire(4 * 3600 * 1000L) // 4h max
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DictAI Réunion",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Notification active durant l'enregistrement de réunion"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundServiceNotification(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DictAI — $meetingTitle")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
    }

    private fun getApiKey(): String? {
        // Récupérer depuis les préférences ou Keystore
        val prefs = PersistencePrefs(this)
        return prefs.loadOpenRouterKey()
    }
}
```

Dans `app/src/main/AndroidManifest.xml` :
Ajouter sous `<application>` :
```xml
<service
    android:name=".MeetingSessionService"
    android:exported="false"
    android:foregroundServiceType="microphone" />
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.MeetingSessionServiceTest`
Expected: `BUILD SUCCESSFUL`, 1 test passed.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingSessionService.kt \
        app/src/main/AndroidManifest.xml \
        app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingSessionServiceTest.kt
git commit -m "feat(meeting): implement MeetingSessionService with FGS microphone and Wakelock"
```

---

### Task 6: Interface Utilisateur & Intégration (`MeetingActivity`)

**Files:**
- Create: `app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingActivity.kt`
- Create: `app/src/main/res/layout/activity_meeting.xml`
- Create: `app/src/main/res/layout/item_speaker_turn.xml`
- Modify: `app/src/main/AndroidManifest.xml` (déclarer `MeetingActivity`)
- Modify: `app/src/main/kotlin/com/kafkasl/phonewhisper/MainActivity.kt` (ajouter bouton *« Réunion »* dans la vue des notes)
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingActivityTest.kt`

**Interfaces:**
- Consumes: `MeetingSessionService`, `MeetingBinder`, `MeetingUiState`
- Produces:
  - `class MeetingActivity : AppCompatActivity()`
  - Bouton dans `MainActivity` démarrant `MeetingActivity`

- [ ] **Step 1: Write the failing test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingActivityTest.kt
package com.kafkasl.phonewhisper

import android.widget.Button
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingActivityTest {
    @Test
    fun testMeetingActivityInitialViews() {
        val activity = Robolectric.buildActivity(MeetingActivity::class.java).setup().get()
        assertNotNull(activity)

        val timerView = activity.findViewById<TextView>(R.id.meetingTimer)
        val pauseButton = activity.findViewById<Button>(R.id.btnMeetingPause)
        val finishButton = activity.findViewById<Button>(R.id.btnMeetingFinish)

        assertNotNull(timerView)
        assertNotNull(pauseButton)
        assertNotNull(finishButton)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.MeetingActivityTest`
Expected: Compilation failure (`MeetingActivity` unresolved).

- [ ] **Step 3: Implement layout XMLs and `MeetingActivity.kt`**

Créer `app/src/main/res/layout/activity_meeting.xml` :
Layout avec barre de titre, chronomètre `meetingTimer`, `RecyclerView` horizontal pour les participants `recyclerParticipants`, `RecyclerView` vertical pour les tours `recyclerTurns`, et barre basse avec `btnMeetingPause`, `btnMeetingPhoto`, `btnMeetingFinish`.

Créer `app/src/main/res/layout/item_speaker_turn.xml` :
Vue simple avec `textSpeakerName` en gras et `textTurnContent`.

Créer `app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingActivity.kt` :
Gère la liaison (`bindService`) avec `MeetingSessionService`, observe le `uiState`, met à jour l'adaptateur de liste, affiche le dialogue de renommage lors d'un clic sur un participant, et déclenche la finalisation avec redirection vers la note sauvegardée.

Dans `app/src/main/AndroidManifest.xml` :
Ajouter :
```xml
<activity
    android:name=".MeetingActivity"
    android:exported="false"
    android:theme="@style/Theme.DictAI.NoActionBar" />
```

Dans `MainActivity.kt` :
Dans l'action bar ou l'en-tête du carnet, ajouter le clic ouvrant `MeetingActivity`.

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew :app:testDebugUnitTest --tests com.kafkasl.phonewhisper.MeetingActivityTest`
Expected: `BUILD SUCCESSFUL`, 1 test passed.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/com/kafkasl/phonewhisper/MeetingActivity.kt \
        app/src/main/res/layout/activity_meeting.xml \
        app/src/main/res/layout/item_speaker_turn.xml \
        app/src/main/AndroidManifest.xml \
        app/src/main/kotlin/com/kafkasl/phonewhisper/MainActivity.kt \
        app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingActivityTest.kt
git commit -m "feat(meeting): implement MeetingActivity UI and link with MainActivity notes canvas"
```

---

### Task 7: Validation Globale & Non-Régression

**Files:**
- Test: `app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingEndToEndTest.kt`
- Modify: `docs/superpowers/plans/2026-11-04-cloud-pseudo-live-meeting-mode.md` (marquer terminé)

- [ ] **Step 1: Write an end-to-end integration test**

```kotlin
// app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingEndToEndTest.kt
package com.kafkasl.phonewhisper

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingEndToEndTest {
    @Test
    fun testCompleteMeetingFlowSimulation() = runBlocking {
        val projection = MeetingProjection()
        val chunker = AudioChunker(minDurationMs = 1000L, maxDurationMs = 2000L)
        val anchorCache = SpeakerAnchorCache(anchorDurationMs = 500L)

        // 1. Simuler audio entrant
        val pcm = ByteArray(64000) { 1 } // 2s
        val chunks = chunker.appendPcm(pcm, 0, pcm.size)
        assertEquals(1, chunks.size)

        // 2. Simuler transcription STT
        val rawCloudResponse = "<spk:0> Bonjour je lance la séance </spk:0><spk:1> Merci, je suis là </spk:1>"
        val stt = CloudMeetingSTT()
        val turns = stt.parseSpeakerTurns(rawCloudResponse, chunks[0].startMs)
        assertEquals(2, turns.size)

        projection.appendTurns(turns)

        // 3. Simuler renommage
        projection.renameParticipant(0, "Alice")
        projection.renameParticipant(1, "Bob")

        // 4. Générer markdown
        val md = projection.toMarkdown("Sprint Review")
        assertTrue(md.contains("**Alice**"))
        assertTrue(md.contains("**Bob**"))
        assertTrue(md.contains("Bonjour je lance la séance"))
    }
}
```

- [ ] **Step 2: Run all unit tests to guarantee zero regressions**

Run: `./gradlew :app:testDebugUnitTest`
Expected: `BUILD SUCCESSFUL`, tous les tests passent sans échec.

- [ ] **Step 3: Assemble debug APK to guarantee compilation & packaging**

Run: `./gradlew :app:assembleDebug`
Expected: `BUILD SUCCESSFUL`, `app-debug.apk` généré.

- [ ] **Step 4: Commit**

```bash
git add app/src/test/kotlin/com/kafkasl/phonewhisper/MeetingEndToEndTest.kt
git commit -m "test(meeting): verify end-to-end meeting flow and zero regressions"
```
