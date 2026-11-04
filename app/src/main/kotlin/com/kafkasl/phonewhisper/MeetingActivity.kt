package com.kafkasl.phonewhisper

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MeetingActivity : AppCompatActivity() {

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var observeJob: Job? = null
    private var meetingService: MeetingSessionService? = null
    private var isBound = false

    private lateinit var timerView: TextView
    private lateinit var statusTextView: TextView
    private lateinit var titleInput: EditText
    private lateinit var pauseButton: Button
    private lateinit var finishButton: Button
    private lateinit var btnBack: ImageButton
    private lateinit var recyclerTurns: RecyclerView
    private lateinit var recyclerParticipants: RecyclerView

    private val turnsAdapter = SpeakerTurnsAdapter()
    private val participantsAdapter = ParticipantsAdapter { participant ->
        showRenameDialog(participant)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? MeetingSessionService.MeetingBinder
            meetingService = localBinder?.service
            isBound = true

            // Démarrer la réunion si elle est encore IDLE
            meetingService?.let { service ->
                if (service.uiState.value.status == MeetingStatus.IDLE) {
                    val initialTitle = titleInput.text.toString().ifBlank { "Réunion" }
                    service.startMeeting(initialTitle)
                }
                observeState(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            meetingService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_meeting)

        timerView = findViewById(R.id.meetingTimer)
        statusTextView = findViewById(R.id.meetingStatusText)
        titleInput = findViewById(R.id.meetingTitleInput)
        pauseButton = findViewById(R.id.btnMeetingPause)
        finishButton = findViewById(R.id.btnMeetingFinish)
        btnBack = findViewById(R.id.btnMeetingBack)
        recyclerTurns = findViewById(R.id.recyclerTurns)
        recyclerParticipants = findViewById(R.id.recyclerParticipants)

        recyclerTurns.layoutManager = LinearLayoutManager(this)
        recyclerTurns.adapter = turnsAdapter

        recyclerParticipants.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        recyclerParticipants.adapter = participantsAdapter

        btnBack.setOnClickListener {
            handleBackPressed()
        }

        pauseButton.setOnClickListener {
            val service = meetingService ?: return@setOnClickListener
            if (service.uiState.value.status == MeetingStatus.RECORDING) {
                service.pauseMeeting()
            } else if (service.uiState.value.status == MeetingStatus.PAUSED) {
                service.resumeMeeting()
            }
        }

        finishButton.setOnClickListener {
            activityScope.launch {
                meetingService?.finalizeMeeting()
                finish()
            }
        }

        // Lier au service
        val intent = Intent(this, MeetingSessionService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun observeState(service: MeetingSessionService) {
        observeJob?.cancel()
        observeJob = activityScope.launch {
            service.uiState.collect { state ->
                renderUi(state)
            }
        }
    }

    private fun renderUi(state: MeetingUiState) {
        // Chronomètre
        val minutes = (state.durationMs / 60000)
        val seconds = (state.durationMs % 60000) / 1000
        timerView.text = "%02d:%02d".format(minutes, seconds)

        // Statut et bouton pause
        when (state.status) {
            MeetingStatus.RECORDING -> {
                pauseButton.text = "Pause"
                statusTextView.text = "Enregistrement en cours…"
            }
            MeetingStatus.PAUSED -> {
                pauseButton.text = "Reprendre"
                statusTextView.text = "En pause"
            }
            MeetingStatus.FINALIZING -> {
                pauseButton.isEnabled = false
                finishButton.isEnabled = false
                statusTextView.text = "Finalisation de la note…"
            }
            MeetingStatus.IDLE -> {
                statusTextView.text = "Prêt"
            }
            MeetingStatus.ERROR -> {
                statusTextView.text = state.errorMessage ?: "Erreur"
            }
        }

        // Participants
        participantsAdapter.submitList(state.participants.values.toList())

        // Tours
        val wasAtBottom = !recyclerTurns.canScrollVertically(1)
        turnsAdapter.submitList(state.turns)
        if (wasAtBottom && state.turns.isNotEmpty()) {
            recyclerTurns.scrollToPosition(state.turns.size - 1)
        }
    }

    private fun showRenameDialog(participant: MeetingParticipant) {
        val input = EditText(this).apply {
            setText(participant.displayName)
            setSelection(text.length)
        }

        AlertDialog.Builder(this)
            .setTitle("Nommer le participant")
            .setView(input)
            .setPositiveButton("Enregistrer") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    meetingService?.renameParticipant(participant.speakerIndex, newName)
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun handleBackPressed() {
        val currentStatus = meetingService?.uiState?.value?.status
        if (currentStatus == MeetingStatus.RECORDING || currentStatus == MeetingStatus.PAUSED) {
            AlertDialog.Builder(this)
                .setTitle("Quitter la réunion ?")
                .setMessage("L'enregistrement en cours sera annulé.")
                .setPositiveButton("Quitter") { _, _ ->
                    meetingService?.cancelMeeting()
                    finish()
                }
                .setNegativeButton("Continuer", null)
                .show()
        } else {
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        activityScope.cancel()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }
}

private class SpeakerTurnsAdapter : RecyclerView.Adapter<SpeakerTurnsAdapter.ViewHolder>() {
    private var items = listOf<SpeakerTurn>()

    fun submitList(newItems: List<SpeakerTurn>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_speaker_turn, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val nameView: TextView = itemView.findViewById(R.id.textSpeakerName)
        private val timeView: TextView = itemView.findViewById(R.id.textTurnTime)
        private val contentView: TextView = itemView.findViewById(R.id.textTurnContent)

        fun bind(turn: SpeakerTurn) {
            nameView.text = "Locuteur ${turn.speakerIndex + 1}"
            val min = turn.timestampMs / 60000
            val sec = (turn.timestampMs % 60000) / 1000
            timeView.text = "%02d:%02d".format(min, sec)
            contentView.text = turn.text
        }
    }
}

private class ParticipantsAdapter(
    private val onClick: (MeetingParticipant) -> Unit
) : RecyclerView.Adapter<ParticipantsAdapter.ViewHolder>() {
    private var items = listOf<MeetingParticipant>()

    fun submitList(newItems: List<MeetingParticipant>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_participant_chip, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], onClick)
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val chipView: TextView = itemView.findViewById(R.id.chipParticipantName)

        fun bind(participant: MeetingParticipant, onClick: (MeetingParticipant) -> Unit) {
            chipView.text = "${participant.displayName} ✎"
            chipView.setOnClickListener { onClick(participant) }
        }
    }
}
