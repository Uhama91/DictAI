package com.kafkasl.phonewhisper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
    private var audioRecord: AudioRecord? = null

    companion object {
        const val CHANNEL_ID = "dictai_meeting_channel"
        const val NOTIFICATION_ID = 4040
        private const val SAMPLE_RATE = 16000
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
        startAudioRecording()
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

    internal suspend fun finalizeMeeting(): TranscriptNote? = withContext(Dispatchers.IO) {
        _uiState.value = _uiState.value.copy(status = MeetingStatus.FINALIZING)
        updateNotification("Enregistrement de la transcription…")

        stopAudioRecording()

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

        // Créer TranscriptNote via TranscriptNotes
        val storage = AndroidTranscriptNoteStorage(this@MeetingSessionService)
        val notes = TranscriptNotes(storage)
        val markdownContent = projection.toMarkdown(meetingTitle)
        val note = notes.save(id = null, text = markdownContent)
        if (meetingTitle.isNotBlank()) {
            notes.rename(note.id, meetingTitle)
        }

        // Nettoyage strict
        anchorCache.clear()
        draftStore.clearDraft()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)

        _uiState.value = _uiState.value.copy(status = MeetingStatus.IDLE)
        note
    }

    fun cancelMeeting() {
        stopAudioRecording()
        anchorCache.clear()
        draftStore.clearDraft()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        _uiState.value = _uiState.value.copy(status = MeetingStatus.IDLE)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAudioRecording()
        serviceScope.cancel()
        releaseWakeLock()
    }

    private fun startAudioRecording() {
        recordingJob?.cancel()
        recordingJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val minBufSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBufSize <= 0) return@launch

                val bufferSize = maxOf(minBufSize, SAMPLE_RATE * 2)
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    return@launch
                }

                audioRecord = recorder
                recorder.startRecording()

                val buffer = ByteArray(3200) // 100 ms à 16kHz 16bit mono
                while (isActive && _uiState.value.status != MeetingStatus.IDLE) {
                    if (_uiState.value.status == MeetingStatus.PAUSED) {
                        delay(100L)
                        continue
                    }
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val chunks = chunker.appendPcm(buffer, 0, read)
                        _uiState.value = _uiState.value.copy(
                            amplitude = chunker.currentAmplitudeRms
                        )
                        for (chunk in chunks) {
                            processChunk(chunk)
                        }
                    }
                }
            } catch (_: SecurityException) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = "Permission micro non accordée"
                )
            } catch (_: Throwable) {
                // Ignore audio hardware errors in mock/robolectric
            }
        }
    }

    private fun processChunk(chunk: AudioChunk) {
        serviceScope.launch(Dispatchers.IO) {
            val key = getApiKey()
            if (key.isNullOrBlank()) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = "Clé OpenRouter manquante"
                )
                return@launch
            }
            try {
                val turns = cloudStt.transcribeChunk(chunk, anchorCache, key)
                val updatedTurns = projection.appendTurns(turns)
                _uiState.value = _uiState.value.copy(
                    participants = projection.participants,
                    turns = updatedTurns,
                )
                draftStore.saveDraft(projection)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    errorMessage = e.message ?: "Erreur de transcription cloud"
                )
            }
        }
    }

    private fun stopAudioRecording() {
        recordingJob?.cancel()
        recordingJob = null
        try {
            audioRecord?.apply {
                if (recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    stop()
                }
                release()
            }
        } catch (_: Throwable) {}
        audioRecord = null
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
            .setSmallIcon(R.drawable.ic_mic)
            .setOngoing(true)
            .build()
    }

    private fun getApiKey(): String? {
        return SecureCredentialStore(this).load()
    }
}
