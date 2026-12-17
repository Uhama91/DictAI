package com.kafkasl.phonewhisper

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.EditText
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.BaseInputConnection
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min
import java.util.UUID

/** Ensures AudioRecord is never released or read buffers snapshotted while its reader is alive. */
internal class RecordingStopCoordinator(
    private val recordThread: Thread?,
    private val stopRecorder: () -> Unit,
    private val releaseRecorder: () -> Unit,
    private val snapshot: () -> Unit,
) {
    sealed class Result {
        data object Stopped : Result()
        data object TimedOut : Result()
    }

    fun stopJoinRelease(timeoutMs: Long): Result {
        try { stopRecorder() } catch (_: Throwable) {}
        if (!joinFor(timeoutMs)) return Result.TimedOut
        releaseAndSnapshot()
        return Result.Stopped
    }

    /** Used after a bounded wait: it keeps waiting off-main until release is safe. */
    fun awaitExitThenRelease(): Result {
        var interrupted = false
        while (recordThread?.isAlive == true) {
            try { recordThread.join() } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        releaseAndSnapshot()
        return Result.Stopped
    }

    private fun joinFor(timeoutMs: Long): Boolean {
        return try {
            recordThread?.join(timeoutMs)
            recordThread?.isAlive != true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun releaseAndSnapshot() {
        try { releaseRecorder() } catch (_: Throwable) {}
        try { snapshot() } catch (_: Throwable) {}
    }
}

/** Acquires loading ownership before consulting the resident engine, whose lock may wrap a slow JNI open. */
internal object LocalLoadStartGate {
    enum class Decision { START, BUSY, ALREADY_LOADED, DESTROYED }

    fun acquire(
        localLoading: java.util.concurrent.atomic.AtomicBoolean,
        isDestroyed: () -> Boolean,
        isLoaded: () -> Boolean,
    ): Decision {
        if (!localLoading.compareAndSet(false, true)) return Decision.BUSY
        return try {
            when {
                isDestroyed() -> Decision.DESTROYED.also { localLoading.set(false) }
                isLoaded() -> Decision.ALREADY_LOADED.also { localLoading.set(false) }
                else -> Decision.START
            }
        } catch (t: Throwable) {
            localLoading.set(false)
            throw t
        }
    }
}

/** Serializes destruction with publication so a completed background open cannot revive the service. */
internal class LocalEngineLifecycle {
    private val lock = Any()
    private val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun isDestroyed(): Boolean = destroyed.get()

    fun publishIfAlive(publish: () -> Unit): Boolean = synchronized(lock) {
        if (destroyed.get()) return false
        publish()
        true
    }

    fun destroy(clearPublishedEngine: () -> Unit): Boolean = synchronized(lock) {
        if (!destroyed.compareAndSet(false, true)) return false
        clearPublishedEngine()
        true
    }
}

internal fun dispatchResidentClose(
    close: () -> Unit,
    launch: ((() -> Unit) -> Unit) = { task ->
        thread(name = "dictai-release-local-engine") { task() }
    },
) {
    launch(close)
}

/**
 * Maps normalized PCM RMS to the visual wave only. The mapping leaves headroom above ordinary
 * speech instead of saturating as soon as RMS reaches -24 dBFS; PCM and transcription data are
 * untouched.
 */
internal fun visualWaveLevelFromRms(rms: Double): Float {
    // Keep silence quiet while giving ordinary syllables more visual travel than the installed
    // one-pole mapping. A higher full-scale reference leaves room above speech instead of
    // saturating around -24 dBFS; a smooth floor gate prevents tiny noise changes from jumping.
    val floor = 0.008
    val full = 0.24
    val normalized = ((rms - floor) / (full - floor)).coerceIn(0.0, 1.0)
    val floorFade = 0.02
    val gate = (normalized / floorFade).coerceIn(0.0, 1.0)
    val smoothGate = gate * gate * (3.0 - 2.0 * gate)
    val gated = normalized * smoothGate
    // A rational knee is concave but has a finite slope at the floor. It is visual only; the
    // PCM value sent to ASR is unchanged.
    val knee = 0.04
    return (gated * (1.0 + knee) / (gated + knee)).toFloat()
}

class OverlayService : Service() {

    private val overlayPalette: ThemePalette
        get() = ThemeTokens.palette(this)

    companion object {
        private const val TAG = "WhisperPin"
        private const val CHANNEL_ID = "whisperpin_overlay"
        private const val NOTIF_ID = 1001
        private const val SAMPLE_RATE = 16000
        const val ACTION_CAPTURE_RESULT = "com.uhama.whisperpin.CAPTURE_RESULT"
        const val ACTION_EXPORT_CLOSED = "com.uhama.whisperpin.EXPORT_CLOSED"
        const val ACTION_EXPORT_BRIDGE_FOREGROUND = "com.uhama.whisperpin.EXPORT_BRIDGE_FOREGROUND"
        const val EXTRA_EXPORT_BRIDGE_TOKEN = "com.uhama.whisperpin.EXTRA_EXPORT_BRIDGE_TOKEN"
        const val ACTION_OPEN_NOTES = "com.uhama.whisperpin.OPEN_NOTES"
        const val ACTION_ARM_MIC = "com.uhama.whisperpin.ARM_MIC"
        const val ACTION_THEME_CHANGED = "com.uhama.whisperpin.THEME_CHANGED"
        const val ACTION_TOGGLE_MANUAL_HIDE = "com.uhama.whisperpin.TOGGLE_MANUAL_HIDE"
        const val ACTION_REFRESH_SUPPRESSION = "com.uhama.whisperpin.REFRESH_SUPPRESSION"
        const val ACTION_REFRESH_ACCESSIBILITY_STATUS = "com.kafkasl.phonewhisper.REFRESH_ACCESSIBILITY_STATUS"
        private const val DOUBLE_TAP_MS = 280L
        private const val RECORD_STOP_TIMEOUT_MS = 1_000L
        @Volatile var micArmed = false
            private set
        @Volatile var isRunning = false
            private set
    }

    private enum class State { IDLE, RECORDING, PAUSING, PAUSED, TRANSCRIBING, CANCELLING, MIC_UNARMED }

    private class ActiveDictationRun(
        val session: DictationAsrSession,
        val formatOptions: RecordingOptions,
        val purpose: DictationPurpose,
        val cancellation: DictationCancellationCoordinator = DictationCancellationCoordinator(),
    ) {
        val historyId = java.util.UUID.randomUUID().toString()
        val captureGate = RecordingCaptureGate()
        @Volatile var pauseWorker: Thread? = null
        var resumeAfterPause = false
        var archiveAsNote = false
        var exportNote = false
        var reviewNoteInsertionAfterFinish = false
        var afterCompletion: (() -> Unit)? = null
        var automaticNoteShare = true
        var finishAfterPause = false
        var finishAfterCapture = false
        var pendingPreview: Pair<String, String>? = null
        val finalPublication = DictationFinalPublicationGate(DOUBLE_TAP_MS)
        val completion = DictationRunCompletionGate()
        val cancellationWaitStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        var stoppedAtMs = 0L
        var formatStage: String? = null
        var startRequestedAtMs = 0L
        @Volatile var readerStartedAtMs = 0L
        @Volatile var firstAudioAtMs = 0L
    }

    private val prefs by lazy { PersistencePrefs(this) }
    private val formatSession = DictationFormatSessionController()
    @Volatile private var state = State.MIC_UNARMED
    private var recordThread: Thread? = null
    private var container: View? = null
    private var pill: FrameLayout? = null
    private var wave: CursiveWaveView? = null
    private var pauseIndicator: TextView? = null
    private var gestureHint: TextView? = null
    private var stateIndicator: OverlayStateIndicatorView? = null
    private var loader: LoadingBorderView? = null
    private var liveText: OverlayTranscriptEditor? = null
    private var updatingLiveText = false
    private var liveEditorChanging = false
    private var imageIdsBeforeTextEdit: Set<String> = emptySet()
    private val vocabularyTracker = VocabularyCorrectionTracker()
    private var vocabularySuggestion: VocabularyCorrectionTracker.Suggestion? = null
    private var vocabularyBanner: LinearLayout? = null
    private var vocabularySuggestionText: TextView? = null
    private var vocabularyOffer: Runnable? = null
    private var vocabularyDismiss: Runnable? = null
    private var mediaToolbar: LinearLayout? = null
    private val editableTranscript = EditableTranscript()
    private var formatDialog: AlertDialog? = null
    private var livePanel: FrameLayout? = null
    /** Transparent envelope for the panel window; the rounded body clips its own children. */
    private var livePanelBody: FrameLayout? = null
    private var bubblePointer: OverlayBubblePointerView? = null
    private var liveScroll: ScrollView? = null
    private var tailFollower: TranscriptTailFollower? = null
    private var panelTitle: TextView? = null
    private var panelExpandButton: ImageButton? = null
    private var editorActionsRow: LinearLayout? = null
    private var keyboardInset = 0
    private var panelExpanded = false
    private var panelCompact = false
    private var panelTransitionAnimator: ValueAnimator? = null
    private var panelTransitionTarget: Rect? = null
    private var panelTransitionRequested = false
    private var lastPanelScreen: Rect? = null
    private var pillPositionBeforeKeyboard: Point? = null
    private var panelHidden = false
    private val draftStore by lazy { DictationDraftStore(this) }
    private var recoveredDraft: String? = null
    private val notes by lazy { TranscriptNotes(AndroidTranscriptNoteStorage(this)) }
    private var activeNoteId: String? = null
    private var notesMenuVisible = false
    private var refreshingSyncedNotesMenu = false
    private val synchronizedData = {
        notes.reloadFromStorage()
        val replacement = draftStore.noteId
        if (activeNoteId != replacement && replacement != null && notes.get(replacement) != null) {
            activeNoteId = replacement
        }
        refreshNoteImages()
        if (notesMenuVisible && floatingMenu != null) {
            refreshingSyncedNotesMenu = true
            try { showNotesOverlay(notesView) } finally { refreshingSyncedNotesMenu = false }
        }
    }
    private var notesView: OverlayNavigationLoader.NotesView = OverlayNavigationLoader.NotesView.Root
    private var pendingFolderChoiceNoteId: String? = null
    private var purpose = DictationPurpose.MESSAGE
    @Volatile private var meetingModeActive = false
    @Volatile private var activeMeetingSessionId: String? = null
    private val meetingSessionStore by lazy { MeetingSessionStore(this) }
    private val meetingEngine = MeetingStructuringEngine()
    private val noteInsertionGate = NoteInsertionGate()
    private var noteInsertionDialog: AlertDialog? = null
    private var noteInsertButton: TextView? = null
    private var noteBackButton: TextView? = null
    private var noteDoneButton: TextView? = null
    private val imageStore by lazy { NoteImageStore(this) }
    private val imageBlockRenderer by lazy { TranscriptImageBlockRenderer(this) }
    private var captureWindowsHidden = false
    private var preserveImageClipboard = false
    private var imageDeliveryBusy = false
    private var screenshotBatchBar: ScreenshotBatchBar? = null
    private var screenshotBatchBarAdded = false
    private var screenshotBatchId: String? = null
    private var acceptedBatchRetry: PendingNoteCapture? = null
    private var screenshotBatchParams: WindowManager.LayoutParams? = null
    private var screenshotCaptureBusy = false
    private var exportAfterImageDelivery: String? = null
    private var archiveAfterImageDelivery = false
    private var messageAfterImageDelivery = false
    private var imageStrip: LinearLayout? = null
    private var imageStripScroll: android.widget.HorizontalScrollView? = null
    private var mediaButtons = mutableListOf<ImageButton>()
    private var shownImageIds = emptyList<String>()

    private val exportController by lazy { OverlayExportController(this, main) }
    private var exportPanel: OverlayExportPanel? = null
    private var exportNoteId: String? = null
    private val exportAccessibilityPrevious = mutableMapOf<View, Int>()

    // Fluidity components (Boxes 1-4)
    private val livePreviewPipeline by lazy {
        LivePreviewPipeline<Pair<EditableTranscript.UpdateResult, String>>(
            coalesceMs = 100L,
            transform = transformLabel@{ committed, tentative ->
                val run = activeRun ?: return@transformLabel Pair(EditableTranscript.UpdateResult("", 0), committed)
                val text = listOf(committed.trim(), tentative.trim()).filter { it.isNotEmpty() }.joinToString(" ")
                if (text.isBlank()) Pair(EditableTranscript.UpdateResult("", 0), committed)
                else Pair(editableTranscript.updateWithCaret(text, run.formatOptions.language,
                    vocabularyCache) { normalizeRecognizedText(it, run.formatOptions) }, committed)
            },
            deliver = deliverLabel@{ (result, committed) ->
                val run = activeRun ?: return@deliverLabel
                DictationPreviewPublicationGate.publishIfAllowed(
                    isCurrentRun = isCurrentRun(run),
                    isRecording = state == State.RECORDING,
                    cancellation = run.cancellation,
                ) {
                    val editor = liveText ?: return@publishIfAllowed
                    if (result.text.isNotEmpty()) editor.hint = "Touchez pour corriger pendant la dictée"
                    val oldProjection = imageBlockRenderer.read(editor)
                    val old = oldProjection.rawText()
                    if (old != result.text) {
                        updatingLiveText = true
                        try {
                            val prefix = old.commonPrefixWith(result.text).length
                            val suffix = old.drop(prefix).commonSuffixWith(result.text.drop(prefix)).length
                            val selectionStart = oldProjection.rawOffsetForEditor(editor.selectionStart.coerceAtLeast(0))
                            val selectionEnd = oldProjection.rawOffsetForEditor(editor.selectionEnd.coerceAtLeast(0))
                            val blocks = oldProjection.blocks.map { block ->
                                val moved = DraftImageContext.move(
                                    listOf(DraftImageCapture(block.id, block.rawOffset)),
                                    old,
                                    result.text,
                                ).single()
                                block.copy(rawOffset = moved.offset)
                            }
                            val nextProjection = TranscriptImageBlocks.fromBlocks(result.text, blocks)
                            val mappedSelection = TranscriptSelectionMapping.afterReplacement(
                                selectionStart, selectionEnd, prefix, old.length - suffix,
                                result.text.length - suffix, result.text.length,
                            )
                            renderTranscriptProjection(
                                nextProjection,
                                mappedSelection?.start,
                                mappedSelection?.end,
                            )
                        } finally { updatingLiveText = false }
                    }
                    asyncDraftPersister.schedule(result.text)
                    checkpointMeetingParagraphs(committed)
                    setLivePreviewVisible(true)
                    tailFollower?.changed()
                }
            },
        )
    }
    private val asyncDraftPersister by lazy { AsyncDraftPersister<String>(
        debounceMs = 400L,
        writer = { text -> draftStore.save(text) },
    ) }
    private var vocabularyCache = emptyList<String>()
    private val navigationLoader by lazy {
        OverlayNavigationLoader(
            notes = notes,
            meetingSessionStore = meetingSessionStore,
            context = this@OverlayService,
            deliver = { runnable -> main.post(runnable) },
            ioDispatcher = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            uiDispatcher = main,
        )
    }
    private var returnToTailButton: ImageButton? = null
    private data class ExportResume(
        val liveVisible: Boolean,
        val panelHidden: Boolean,
        val panelExpanded: Boolean,
        val purpose: DictationPurpose,
        val activeNoteId: String?,
        val recoveredDraft: String?,
        val selectionStart: Int,
        val selectionEnd: Int,
        val fromNotesMenu: Boolean,
    )
    private var exportResume: ExportResume? = null
    private var exportBridgeHidden = false
    private var exportBridgeToken: String? = null
    private var bridgeWasLiveVisible = false
    private var bridgeWasContainerVisible = false

    private var floatingMenu: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var liveParams: WindowManager.LayoutParams? = null
    private var audioRecord: AudioRecord? = null
    private var pcm: java.io.ByteArrayOutputStream? = null
    @Volatile private var asrEngine: DictationAsrEngine? = null
    @Volatile private var asrSession: DictationAsrSession? = null
    @Volatile private var activeRun: ActiveDictationRun? = null
    @Volatile private var loadedModelName: String? = null
    private var baseButtonW = 0
    private var baseButtonH = 0
    private var livePanelW = 0
    private var livePanelH = 0
    private var currentAnchor: Anchor? = null
    private var panelEdge: Edge? = null
    private val panelPrefs by lazy { OverlayPanelPrefs(this) }
    private var reducedPanelRect: Rect? = null
    private var reducedPanelRectScreen: Rect? = null
    private var customPanelPlacement = false
    private var panelBodyRect: Rect? = null
    private var panelMoveHandle: View? = null
    private val panelResizeHandles = mutableMapOf<PanelResizeHandle, View>()
    private var panelGestureStartRect: Rect? = null
    private var panelGestureStartScreen: Rect? = null
    private var panelGestureStartX = 0f
    private var panelGestureStartY = 0f
    private var panelGestureLastX = 0f
    private var panelGestureLastY = 0f
    private var panelGestureHandle: PanelResizeHandle? = null
    private var bubblePointerLength = 0
    private var bubblePointerTargetX = Float.NaN
    private var bubblePointerTargetY = Float.NaN
    private var livePanelAdded = false
    private var livePreviewVisible = false
    private var pillAttached = false
    private var overlaySuppressed = false
    private var suppressionController: OverlaySuppressionController? = null
    private var lastNightMode = Configuration.UI_MODE_NIGHT_UNDEFINED
    private val localLoading = java.util.concurrent.atomic.AtomicBoolean(false)
    private val localEngineLifecycle = LocalEngineLifecycle()
    private val residentAsrEngine = ResidentEngine<DictationAsrEngine>()
    private val main = Handler(Looper.getMainLooper())
    private val tapCoordinator = DictationTapGestureCoordinator(DOUBLE_TAP_MS)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        lastNightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        micArmed = false
        createChannel()
        val controller = OverlaySuppressionController(this) { shouldDetach, _ ->
            applyOverlaySuppression(shouldDetach)
        }
        suppressionController = controller
        overlaySuppressed = controller.currentDecision().shouldDetachWindow
        if (!startForegroundSpecialUse()) return
        isRunning = true
        showButton()
        purpose = draftStore.purpose
        recoveredDraft = draftStore.load()
        activeNoteId = draftStore.noteId?.takeIf { notes.get(it) != null }
        recoveredDraft?.let { text ->
            val projection = storedTranscriptProjection(text)
            recoveredDraft = projection.rawText()
            editableTranscript.edit(projection.rawText())
            renderTranscriptProjection(projection, projection.rawText().length, projection.rawText().length)
            panelHidden = !prefs.showTranscript
            setState(State.PAUSED)
            setLivePreviewVisible(true)
        }
        recoverPendingImage()
        refreshNoteImages()
        ensureLocalLoaded()
        PreferenceSyncCoordinator.get(this).observeData(synchronizedData)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isRunning && (intent?.action == ACTION_REFRESH_ACCESSIBILITY_STATUS || intent?.action == null)) {
            updateNotif()
        }
        if (intent?.action == ACTION_CAPTURE_RESULT) finishPendingImage()
        if (intent?.action == ACTION_THEME_CHANGED) refreshOverlayTheme()
        if (intent?.action == ACTION_EXPORT_CLOSED && state == State.PAUSED &&
            activeNoteId != null && activeNoteId == intent.getStringExtra("noteId")) {
            panelHidden = false
            setLivePreviewVisible(true)
        }
        val bridgeToken = intent?.getStringExtra(EXTRA_EXPORT_BRIDGE_TOKEN)
        if (intent?.action == ACTION_EXPORT_BRIDGE_FOREGROUND &&
            !bridgeToken.isNullOrBlank() && bridgeToken == exportBridgeToken
        ) {
            restoreAfterExportBridge()
        }
        if (intent?.action == ACTION_ARM_MIC) {
            promoteMic()
            wake()
            // Si le modèle local n'était pas dispo au démarrage (pas encore téléchargé),
            // on retente de le charger (un seul chargement à la fois, cf. ensureLocalLoaded).
            ensureLocalLoaded()
        }
        if (intent?.action == ACTION_TOGGLE_MANUAL_HIDE) {
            val suppressionPrefs = OverlaySuppressionPrefs(this)
            suppressionPrefs.manualHidden = !suppressionPrefs.manualHidden
            refreshSuppressionAndNotify()
            OverlayQuickTileService.requestRefresh(this)
        }
        if (intent?.action == ACTION_REFRESH_SUPPRESSION) {
            refreshSuppressionAndNotify()
            OverlayQuickTileService.requestRefresh(this)
        }
        if (intent?.action == ACTION_OPEN_NOTES) {
            if (exportPanel != null) {
                closeNoteExport()
                showNotesOverlay()
                return START_STICKY
            }
            archiveOrShowNotes()
        }
        return START_STICKY
    }

    /** Charge le modèle local hors thread principal; l'ancien moteur est fermé avant toute nouvelle ouverture. */
    private fun ensureLocalLoaded() {
        if (activeRun != null) return
        val selectedModel = TranscriptionEngine.selectedModelName(this)
        when (LocalLoadStartGate.acquire(
            localLoading = localLoading,
            isDestroyed = localEngineLifecycle::isDestroyed,
            isLoaded = { residentAsrEngine.isLoaded(selectedModel) },
        )) {
            LocalLoadStartGate.Decision.START -> Unit
            LocalLoadStartGate.Decision.BUSY,
            LocalLoadStartGate.Decision.ALREADY_LOADED,
            LocalLoadStartGate.Decision.DESTROYED -> return
        }
        thread {
            try {
                asrSession?.cancelAndAwait()
                asrSession = null
                val loaded = residentAsrEngine.replace(selectedModel) {
                    DictationAsrEngineFactory.create(this, selectedModel)
                }
                val published = localEngineLifecycle.publishIfAlive {
                    asrEngine = loaded
                    loadedModelName = selectedModel
                }
                if (!published) residentAsrEngine.close()
                if (published && LfmFormatEngine.isModelInstalled(this)) {
                    LfmFormatEngine.warm(this)
                }
            }
            finally { localLoading.set(false) }
        }
    }

    private fun accessibilityRepairIntent(): Intent {
        val settingsIntent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (settingsIntent.resolveActivity(packageManager) != null) {
            settingsIntent
        } else {
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "DictAI", NotificationManager.IMPORTANCE_MIN)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun executeInsertion(text: String, preserveClipboard: Boolean): InjectionResult {
        val result = runCatching {
            InsertionDiagnostics.insert(this, text, preserveClipboard)
        }.getOrElse {
            Log.w(TAG, "event=injection outcome=failure type=${it.javaClass.simpleName}")
            InjectionResult.Failed
        }
        if (InjectionGateway.current() == null) {
            updateNotif()
        }
        return result
    }

    private fun buildNotification(): Notification {
        val manualHidden = OverlaySuppressionPrefs(this).manualHidden
        val toggleIntent = Intent(this, OverlayService::class.java).apply {
            action = ACTION_TOGGLE_MANUAL_HIDE
        }
        val togglePendingIntent = PendingIntent.getForegroundService(
            this,
            0,
            toggleIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val actionIcon = if (manualHidden) R.drawable.ic_panel_restore else R.drawable.ic_panel_hide
        val actionTitle = if (manualHidden) "Afficher la pastille" else "Masquer la pastille"
        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(this, actionIcon),
            actionTitle,
            togglePendingIntent,
        ).build()

        val healthAlert = AccessibilityHealthPolicy.evaluate(
            AccessibilitySetup.status(this),
            AccessibilityHealthStore(this).wasEverConnected
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("DictAI actif")
            .setSmallIcon(R.drawable.ic_mic)
            .addAction(toggleAction)
            .setOngoing(true)

        when (healthAlert) {
            AccessibilityHealthAlert.RECONNECT_REQUIRED,
            AccessibilityHealthAlert.REVOKED_AFTER_USE -> {
                builder.setContentText(
                    if (healthAlert == AccessibilityHealthAlert.RECONNECT_REQUIRED)
                        "Insertion déconnectée par Android — touchez pour rétablir"
                    else
                        "Insertion désactivée — touchez pour réactiver"
                )
                val intent = accessibilityRepairIntent()
                val pending = android.app.PendingIntent.getActivity(
                    this, 1, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentIntent(pending)
            }
            AccessibilityHealthAlert.NONE -> {
                val contentText = if (overlaySuppressed || manualHidden) {
                    "Pastille masquée · appuyez pour réafficher"
                } else {
                    when (state) {
                        State.MIC_UNARMED -> "Ouvre l'app pour activer le micro"
                        State.RECORDING -> "Enregistrement..."
                        State.PAUSING -> "Mise en pause…"
                        State.PAUSED -> "Dictée en pause — appuyez pour reprendre"
                        State.TRANSCRIBING -> "Transcription..."
                        State.CANCELLING -> "Annulation de la dictée…"
                        else -> "Appuie sur le bouton pour dicter"
                    }
                }
                builder.setContentText(contentText)
                val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val pending = android.app.PendingIntent.getActivity(
                    this, 0, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentIntent(pending)
            }
        }
        return builder.build()
    }

    private fun refreshSuppressionAndNotify() {
        val decision = suppressionController?.evaluateNow()
        if (decision != null) {
            applyOverlaySuppression(decision.shouldDetachWindow)
        }
        updateNotif()
    }

    private fun applyOverlaySuppression(shouldDetach: Boolean) {
        if (localEngineLifecycle.isDestroyed()) return
        val changed = overlaySuppressed != shouldDetach
        overlaySuppressed = shouldDetach
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (shouldDetach) {
            main.removeCallbacks(collapse)
            container?.animate()?.cancel()
            dismissFloatingMenu()
            hideScreenshotBatchBar()
            if (livePanelAdded) {
                cancelPanelTransition()
                releaseTranscriptFocus()
                livePanel?.let { panel -> runCatching { wm.removeViewImmediate(panel) } }
                livePanelAdded = false
            }
            if (pillAttached) {
                container?.let { view -> runCatching { wm.removeViewImmediate(view) } }
                pillAttached = false
            }
        } else {
            if (!pillAttached && container != null && params != null && android.provider.Settings.canDrawOverlays(this)) {
                val attached = runCatching {
                    wm.addView(container, params)
                    true
                }.getOrDefault(false)
                pillAttached = attached
                if (attached) {
                    container?.alpha = 1f
                    container?.post { wave?.settle() }
                    scheduleCollapse()
                }
            }
            if (pillAttached && livePreviewVisible && !panelHidden && !captureWindowsHidden && !exportBridgeHidden) {
                val panel = livePanel
                val panelParams = liveParams
                if (panel != null && panelParams != null && !livePanelAdded) {
                    val panelOk = runCatching {
                        wm.addView(panel, panelParams)
                        true
                    }.getOrDefault(false)
                    livePanelAdded = panelOk
                    if (panelOk) {
                        panel.visibility = View.VISIBLE
                        currentAnchor?.let(::positionLivePanel)
                    }
                } else if (livePanelAdded && panel != null) {
                    panel.visibility = View.VISIBLE
                    currentAnchor?.let(::positionLivePanel)
                }
            }
            if (pillAttached && captureWindowsHidden && screenshotBatchId != null) {
                imageStore.pending()?.takeIf { it.id == screenshotBatchId }?.let(::showScreenshotBatchBar)
            }
        }
        if (changed) updateNotif()
    }

    private fun startForegroundSpecialUse(): Boolean {
        return try {
            startForeground(
                NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground specialUse echec: ${e.javaClass.simpleName} -> stopSelf")
            prefs.lastError = e.javaClass.simpleName
            stopSelf()
            false
        }
    }

    private fun promoteMic() {
        if (micArmed) return
        try {
            startForeground(
                NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            micArmed = true
            setState(if (recoveredDraft != null) State.PAUSED else State.IDLE)
            Log.i(TAG, "Mic arme")
        } catch (e: Exception) {
            Log.e(TAG, "promoteMic echec: ${e.javaClass.simpleName}")
            micArmed = false
            setState(State.MIC_UNARMED)
        }
    }

    private fun updateNotif() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun startRec() {
        dismissFloatingMenu()
        val requestedAt = SystemClock.elapsedRealtime()
        val dictationMode = formatSession.takeModeForDictation()
        if (dictationMode.id != "normal" && LfmFormatEngine.isModelInstalled(this)) {
            LfmFormatEngine.warm(this)
        }
        val selectedModel = TranscriptionEngine.selectedModelName(this)
        when (RecordingStartGate.decide(
            localLoading = localLoading.get(),
            selectedModel = selectedModel,
            loadedModel = loadedModelName,
            hasAsrEngine = asrEngine != null,
        )) {
            RecordingStartGate.Decision.START -> Unit
            RecordingStartGate.Decision.LOADING -> {
                toast("Chargement du modèle local…")
                formatSession.resetAfterDictation()
                return
            }
            RecordingStartGate.Decision.RELOAD_REQUIRED -> {
                ensureLocalLoaded()
                toast("Chargement du modèle local…")
                formatSession.resetAfterDictation()
                return
            }
            RecordingStartGate.Decision.UNAVAILABLE -> {
                toast("Modèle local indisponible.")
                formatSession.resetAfterDictation()
                return
            }
        }
        val engine = asrEngine ?: run {
            formatSession.resetAfterDictation()
            return
        }
        val options = RecordingOptions(
            language = prefs.dictationLanguage,
            asrMode = engine.mode,
            numberStyle = prefs.numberStyle,
            lightTextCleanup = prefs.lightTextCleanup,
            selectedFormat = dictationMode,
        )
        val bufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val transaction = RecordingStartupTransaction(
            bufferSize = bufSize,
            createRecorder = {
                AndroidRecordingRecorder(
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(bufSize, SAMPLE_RATE * 2),
                    ),
                )
            },
            openSession = {
                engine.start(options.language) { committed, tentative ->
                    updateLivePreview(committed, tentative)
                }
            },
        )
        val started = when (val result = transaction.start()) {
            is RecordingStartupTransaction.Result.Started -> result
            is RecordingStartupTransaction.Result.Failed -> {
                val message = when (result.reason) {
                    RecordingStartupTransaction.Failure.CONSTRUCTION_FAILED,
                    RecordingStartupTransaction.Failure.START_FAILED -> "Accès au micro refusé"
                    RecordingStartupTransaction.Failure.SESSION_FAILED -> "Transcription locale indisponible."
                    else -> "Mic indisponible."
                }
                toast(message)
                Log.w(TAG, "event=audio_start outcome=${result.reason}")
                formatSession.resetAfterDictation()
                return
            }
        }
        val recorder = started.recorder as? AndroidRecordingRecorder
        if (recorder == null) {
            started.session.cancel()
            toast("Mic indisponible.")
            Log.w(TAG, "event=audio_start outcome=unexpected_recorder")
            formatSession.resetAfterDictation()
            return
        }
        if (activeRun != null) {
            started.session.cancel()
            toast("Dictée déjà en cours.")
            formatSession.resetAfterDictation()
            return
        }
        invalidateNoteInsertion()
        val run = ActiveDictationRun(started.session, options, purpose)
        run.cancellation.onCancel { started.session.cancel() }
        run.startRequestedAtMs = requestedAt
        val ar = recorder.audioRecord
        val recordingPcm = java.io.ByteArrayOutputStream()
        var readerThread: Thread? = null
        try {
            audioRecord = ar
            pcm = recordingPcm
            asrSession = started.session
            activeRun = run
            // Publish the recording state and start draining AudioRecord before
            // draft persistence and panel layout work.  The hardware buffer can
            // otherwise fill while the main thread prepares the overlay, which
            // is most visible as missing words at the beginning of a sentence.
            // setState also refreshes the notification, note thumbnails and
            // panel layout synchronously on the main looper.  Publish the state
            // field first so the reader can drain AudioRecord during that work.
            state = State.RECORDING
            readerThread = launchAudioReader(run, ar, recordingPcm, bufSize)
            setState(State.RECORDING)
            val restored = recoveredDraft
            resetVocabularyLearning()
            tailFollower?.reset()
            editableTranscript.clear()
            if (restored != null) editableTranscript.edit(restored)
            val restoredProjection = storedTranscriptProjection(restored.orEmpty())
            renderTranscriptProjection(restoredProjection, restoredProjection.rawText().length, restoredProjection.rawText().length)
            liveText?.isEnabled = true
            liveText?.hint = "Écoute en cours…"
            if (restored == null) { panelHidden = !prefs.showTranscript; panelExpanded = false }
            recoveredDraft = null
            persistDraft(rawTranscriptText())
            setLivePreviewVisible(true)
            vibrate(20)
            Log.i(TAG, "event=audio_start outcome=ready elapsed_ms=${SystemClock.elapsedRealtime() - requestedAt}")
        } catch (t: Throwable) {
            run.captureGate.pause()
            if (asrSession === started.session) asrSession = null
            if (audioRecord === ar) audioRecord = null
            recordThread = null
            pcm = null
            run.cancellation.cancel()
            val coordinator = RecordingStopCoordinator(
                recordThread = readerThread,
                stopRecorder = { ar.stop() },
                releaseRecorder = { ar.release() },
                snapshot = {},
            )
            // Keep the run busy until both AudioRecord and the native session
            // have exited; a second tap must not open another microphone first.
            setState(State.CANCELLING)
            thread(name = "dictai-start-failure-stop") {
                if (coordinator.stopJoinRelease(RECORD_STOP_TIMEOUT_MS) == RecordingStopCoordinator.Result.TimedOut) {
                    coordinator.awaitExitThenRelease()
                }
                awaitSessionExit(run)
                main.post {
                    if (localEngineLifecycle.isDestroyed() || activeRun !== run) return@post
                    activeRun = null
                    setLivePreviewVisible(false)
                    setState(State.IDLE)
                }
            }
            Log.w(TAG, "event=audio_start outcome=publication_failure type=${t.javaClass.simpleName}")
        }
    }

    private fun launchAudioReader(
        run: ActiveDictationRun,
        recorder: AudioRecord,
        recordingPcm: java.io.ByteArrayOutputStream,
        bufferSize: Int,
    ): Thread {
        val reader = Thread({
            run.readerStartedAtMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "event=audio_reader_start startup_ms=${run.readerStartedAtMs - run.startRequestedAtMs}")
            // Read 20 ms at a time; the recorder keeps its larger hardware buffer.
            val buf = ByteArray(minOf(bufferSize, SAMPLE_RATE / 50 * 2))
            var firstFrame = true
            try {
                while (state == State.RECORDING && isCurrentRun(run)) {
                    val n = recorder.read(buf, 0, buf.size)
                    if (n > 0) {
                        if (firstFrame) {
                            firstFrame = false
                            run.firstAudioAtMs = SystemClock.elapsedRealtime()
                            Log.i(TAG, "event=audio_first_frame startup_ms=${run.firstAudioAtMs - run.startRequestedAtMs} bytes=$n peak=${peakAmplitude(buf, n)}")
                        }
                        run.captureGate.deliver {
                            recordingPcm.write(buf, 0, n)
                            run.session.acceptPcm16(buf, n)
                            wave?.setLevel(rmsLevel(buf, n))
                        }
                    }
                    if (n < 0 && state == State.RECORDING) error("audio_read_failed")
                }
            } catch (_: Throwable) {
                main.post {
                    if (isCurrentRun(run) && audioRecord === recorder && state == State.RECORDING) {
                        pauseRec()
                        toast("Micro interrompu : dictée conservée en pause.")
                    }
                }
            }
        }, "dictai-audio-reader")
        recordThread = reader
        reader.start()
        return reader
    }

    private fun peakAmplitude(buf: ByteArray, n: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < n) {
            val sample = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
            peak = maxOf(peak, kotlin.math.abs(sample))
            i += 2
        }
        return peak
    }

    private fun pauseRec() {
        if (state != State.RECORDING) return
        val run = activeRun ?: return
        tapCoordinator.reset()
        run.captureGate.pause()
        asyncDraftPersister.flushNow(rawTranscriptText())
        setState(State.PAUSING)
        setLivePreviewVisible(true)
        val recorder = audioRecord
        val reader = recordThread
        // Transfer ownership to the pause worker. Destruction waits for it before closing ASR.
        audioRecord = null
        recordThread = null
        val coordinator = RecordingStopCoordinator(
            recordThread = reader,
            stopRecorder = { recorder?.stop() },
            releaseRecorder = { recorder?.release() },
            snapshot = {},
        )
        val worker = Thread({
            if (coordinator.stopJoinRelease(RECORD_STOP_TIMEOUT_MS) == RecordingStopCoordinator.Result.TimedOut) {
                Log.w(TAG, "event=audio_pause outcome=waiting_for_reader")
                coordinator.awaitExitThenRelease()
            }
            main.post {
                if (!isCurrentRun(run) || localEngineLifecycle.isDestroyed() || state != State.PAUSING) return@post
                setState(State.PAUSED)
                vibrate(20)
                if (run.archiveAsNote || run.finishAfterPause || run.finishAfterCapture) {
                    stopRec()
                } else if (run.resumeAfterPause) {
                    run.resumeAfterPause = false
                    resumeRec()
                }
            }
        }, "dictai-pause-rec")
        run.pauseWorker = worker
        worker.start()
    }

    private fun resumeRec() {
        invalidateNoteInsertion()
        releaseTranscriptFocus()
        if (state == State.PAUSED && activeRun == null && recoveredDraft != null) {
            if (!micArmed) { toast("Ouvrez l’application pour réactiver le micro et reprendre le brouillon."); openApp(); return }
            startRec()
            return
        }
        val run = activeRun ?: return
        if (state == State.PAUSING) {
            run.resumeAfterPause = true
            return
        }
        if (state != State.PAUSED || localEngineLifecycle.isDestroyed()) return
        val recordingPcm = pcm ?: return
        var recorder: AudioRecord? = null
        var readerThread: Thread? = null
        try {
            val bufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            check(bufferSize > 0)
            val resumed = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bufferSize,
            )
            recorder = resumed
            check(resumed.state == AudioRecord.STATE_INITIALIZED)
            resumed.startRecording()
            check(resumed.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            audioRecord = resumed
            tapCoordinator.reset()
            run.captureGate.resume()
            run.startRequestedAtMs = SystemClock.elapsedRealtime()
            state = State.RECORDING
            readerThread = launchAudioReader(run, resumed, recordingPcm, bufferSize)
            setState(State.RECORDING)
        } catch (_: Throwable) {
            run.captureGate.pause()
            recorder?.let { resumed ->
                val coordinator = RecordingStopCoordinator(
                    recordThread = readerThread,
                    stopRecorder = { resumed.stop() },
                    releaseRecorder = { resumed.release() },
                    snapshot = {},
                )
                setState(State.PAUSING)
                thread(name = "dictai-resume-failure-stop") {
                    if (coordinator.stopJoinRelease(RECORD_STOP_TIMEOUT_MS) == RecordingStopCoordinator.Result.TimedOut) {
                        coordinator.awaitExitThenRelease()
                    }
                    main.post {
                        if (localEngineLifecycle.isDestroyed() || activeRun !== run || state != State.PAUSING) return@post
                        setState(State.PAUSED)
                    }
                }
            }
            audioRecord = null
            recordThread = null
            toast("Reprise du micro impossible : texte conservé, réessayez.")
            return
        }
        // Render synchronously on main so an old queued preview cannot overtake a newer one.
        run.pendingPreview?.let { renderLivePreview(run, it.first, it.second) }
        scrollTranscriptToEnd(run)
        vibrate(20)
    }

    private fun isTranscriptEditable(): Boolean =
        state == State.RECORDING || state == State.PAUSING || state == State.PAUSED

    private fun rmsLevel(buf: ByteArray, n: Int): Float {
        var sum = 0.0; var count = 0
        var i = 0
        while (i + 1 < n) {
            val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            val v = s.toShort().toInt(); sum += (v * v).toDouble(); count++; i += 2
        }
        if (count == 0) return 0f
        val rms = Math.sqrt(sum / count) / 32768.0
        return visualWaveLevelFromRms(rms)
    }

    private fun stopRec() {
        if (state != State.RECORDING && state != State.PAUSED) return
        val run = activeRun ?: return
        if (imageDeliveryBusy || hasImageCaptureInFlight()) {
            run.finishAfterCapture = true
            if (state == State.RECORDING) pauseRec()
            return
        }
        run.captureGate.pause()
        asyncDraftPersister.flushNow(rawTranscriptText())
        formatDialog?.dismiss()
        liveText?.isEnabled = false
        resetVocabularyLearning()
        releaseTranscriptFocus()
        run.stoppedAtMs = SystemClock.elapsedRealtime()
        setLivePreviewVisible(false)
        setState(State.TRANSCRIBING)
        run.formatStage = "Transcription…"
        currentAnchor?.let(::positionLivePanel)
        vibrate(20)
        val recorder = audioRecord
        val recordingThread = recordThread
        var capture: RecordingCapture? = null
        val coordinator = RecordingStopCoordinator(
            recordThread = recordingThread,
            stopRecorder = { recorder?.stop() },
            releaseRecorder = { recorder?.release() },
            snapshot = {
                if (audioRecord === recorder) audioRecord = null
                if (recordThread === recordingThread) recordThread = null
                capture = RecordingCapture(
                    run = run,
                    pcm = pcm?.toByteArray() ?: ByteArray(0),
                    session = asrSession ?: run.session,
                    options = run.formatOptions,
                )
                pcm = null
                asrSession = null
            },
        )
        run.completion.markWorkerStarted()
        thread(name = "dictai-stop-rec") {
            try {
                when (coordinator.stopJoinRelease(RECORD_STOP_TIMEOUT_MS)) {
                    RecordingStopCoordinator.Result.Stopped -> {
                        val stoppedCapture = capture ?: RecordingCapture(
                            run,
                            ByteArray(0), null,
                            run.formatOptions,
                        )
                        processStoppedRecording(stoppedCapture)
                    }
                    RecordingStopCoordinator.Result.TimedOut -> {
                        // The reader can no longer feed a result, but release/snapshot still wait for it safely.
                        run.session.cancel()
                        Log.w(TAG, "event=audio_stop outcome=timeout")
                        coordinator.awaitExitThenRelease()
                        awaitSessionExit(run)
                        main.post {
                            if (isCurrentRun(run) && !run.cancellation.isCancelled) {
                                toast("Transcription locale indisponible.")
                            }
                            completeRunOnMain(run)
                        }
                    }
                }
            } finally {
                run.completion.markWorkerDone()
            }
        }
    }

    private data class RecordingCapture(
        val run: ActiveDictationRun,
        val pcm: ByteArray,
        val session: DictationAsrSession?,
        val options: RecordingOptions,
    )

    /** Per-recording snapshot: changing settings while dictating cannot change that result. */
    private data class RecordingOptions @JvmOverloads constructor(
        val language: DictationLanguage,
        val asrMode: DictationAsrMode,
        val numberStyle: NumberStyle = NumberStyle.DIGITS,
        val lightTextCleanup: Boolean = true,
        val selectedFormat: PostProcessingFormat = PostProcessingFormats.normal,
    )

    private fun processStoppedRecording(capture: RecordingCapture) {
        val run = capture.run
        if (run.cancellation.isCancelled) {
            return
        }
        if (capture.pcm.isEmpty()) capture.session?.cancel()
        val t0 = System.currentTimeMillis()
        val r = if (capture.pcm.isEmpty()) TranscriptionEngine.Result(null) else runCatching {
            capture.session?.finish(capture.pcm)
                ?: TranscriptionEngine.Result(null, "Transcription locale indisponible.")
        }.getOrElse { TranscriptionEngine.Result(null, "Transcription locale indisponible.") }
        val transcribeMs = System.currentTimeMillis() - t0
        awaitSessionExit(run)
        if (run.cancellation.isCancelled) {
            return
        }
        val resolvedText = editableTranscript.resolveFinal(r.text, capture.options.language,
            Vocabulary.corrections(this).map { it.second }) { normalizeRecognizedText(it, capture.options) }
        val formatStarted = SystemClock.elapsedRealtime()
        val lightCleanupApplied = !resolvedText.isNullOrBlank() && capture.options.lightTextCleanup &&
            !editableTranscript.hasUserEdits()
        val localText = if (lightCleanupApplied) LightTextCleanup.apply(resolvedText, protectedVocabularyTerms(resolvedText))
            else resolvedText
        if (run.cancellation.isCancelled) {
            return
        }
        if (meetingModeActive && activeMeetingSessionId != null && !run.cancellation.isCancelled) {
            val meetingText = localText ?: resolvedText ?: rawTranscriptText()
            runCatching { DictationHistory(this).recordTranscript(r.text, meetingText, run.historyId) }
            finalizeMeetingRecording(MeetingAssembler.splitParagraphs(meetingText))
            main.post {
                if (isCurrentRun(run) && !run.cancellation.isCancelled) completeRunOnMain(run)
            }
            return
        }
        if (run.archiveAsNote) {
            main.post {
                if (!isCurrentRun(run) || run.cancellation.isCancelled || localEngineLifecycle.isDestroyed()) return@post
                val text = localText ?: rawTranscriptText()
                runCatching { DictationHistory(this).recordTranscript(r.text, text, run.historyId) }
                    .onFailure { toast("L’historique n’a pas pu être enregistré.") }
                val saved = saveNoteWithCaptures(text)
                run.afterCompletion = {
                    toast("Note enregistrée : ${saved.title}")
                    showSavedNoteLocation(saved)
                }
                completeRunOnMain(run)
            }
            return
        }
        val dictationMode = capture.options.selectedFormat
        val needsLfm = dictationMode.id == "list" || dictationMode.id == "email"
        val lfmModelInstalled = needsLfm && LfmFormatEngine.isModelInstalled(this)
        val lfmText = if (needsLfm && !localText.isNullOrBlank() && !editableTranscript.hasUserEdits()) {
            if (!lfmModelInstalled) {
                main.post { toast("Mise en forme locale indisponible — texte brut inséré") }
                null
            } else {
                main.post {
                    if (isCurrentRun(run) && !run.cancellation.isCancelled) {
                        run.formatStage = "Mise en forme locale (${dictationMode.name})…"
                        currentAnchor?.let(::positionLivePanel)
                    }
                }
                LfmFormatEngine.format(
                    context = this,
                    transcript = localText,
                    format = dictationMode,
                    language = capture.options.language,
                    protectedTerms = protectedVocabularyTerms(localText),
                    cancellation = run.cancellation,
                )
            }
        } else null
        if (run.cancellation.isCancelled) return
        val formattedText = lfmText
        val outcome = when {
            editableTranscript.hasUserEdits() -> "Retouches conservées"
            needsLfm -> when {
                localText.isNullOrBlank() -> "Sans mise en forme locale"
                !lfmModelInstalled -> "Modèle local absent · texte brut inséré"
                lfmText != null -> "Mise en forme locale appliquée"
                else -> "Mise en forme locale indisponible · texte brut inséré"
            }
            else -> "Dictée normale · TinyASR + vocabulaire"
        }
        main.post {
            if (isCurrentRun(run) && !run.cancellation.isCancelled) {
                run.formatStage = outcome
                currentAnchor?.let(::positionLivePanel)
            }
        }
        if (needsLfm && !localText.isNullOrBlank() && !editableTranscript.hasUserEdits() && lfmText == null) {
            toast("Mise en forme locale indisponible — texte brut inséré")
        }
        val postprocessMs = SystemClock.elapsedRealtime() - formatStarted
        Log.i(TAG, "event=postprocess format=${dictationMode.id} outcome=${if (formattedText != null) "formatted" else "original"} elapsed_ms=$postprocessMs")
        var finalText = formattedText ?: localText
        if (!finalText.isNullOrBlank() && !editableTranscript.hasUserEdits() && NoteImageMarkers.markers(finalText).isEmpty() &&
            formattedText == null) {
            finalText = FinalPunctuation.apply(finalText, "cleanup")
        }
        if (!finalText.isNullOrBlank() && prefs.trailingSpace) finalText += " "
        val outText = finalText
        val source = if (capture.options.asrMode == DictationAsrMode.STREAMING) "stream" else "batch"
        Log.i(TAG, "event=transcription source=$source outcome=${if (outText.isNullOrBlank()) "empty_or_failure" else "success"} elapsedMs=$transcribeMs")
        main.post {
            if (!isCurrentRun(run) || localEngineLifecycle.isDestroyed()) return@post
            run.finalPublication.submit(SystemClock.uptimeMillis()) {
                val published = run.cancellation.publishIfActive {
                    // This is the publication boundary, including late capture/pause callbacks.
                    // A note can only reach an external field through the explicit confirmation below.
                    val destination = NoteInteractionPolicy.destination(
                        if (purpose == DictationPurpose.NOTE) purpose else run.purpose,
                        archive = run.archiveAsNote, export = run.exportNote,
                    )
                    runCatching { DictationHistory(this).recordTranscript(r.text, outText, run.historyId) }
                        .onFailure { toast("L’historique n’a pas pu être enregistré.") }
                    if (destination != NoteInteractionPolicy.Destination.MESSAGE) {
                        val saved = saveNoteWithCaptures(outText ?: rawTranscriptText())
                        run.afterCompletion = {
                            if (destination == NoteInteractionPolicy.Destination.NOTE_LIST) showSavedNoteLocation(saved)
                            else {
                                openNote(saved)
                                if (destination == NoteInteractionPolicy.Destination.NOTE_EXPORT)
                                    launchNoteExport(saved, automatic = run.automaticNoteShare)
                                else if (run.reviewNoteInsertionAfterFinish) confirmNoteInsertion(saved)
                            }
                        }
                    } else if (!outText.isNullOrBlank()) {
                        activeNoteId?.let { notes.save(it, outText) }
                        Log.i(TAG, "event=dictation_publish stop_to_text_ms=${if (run.stoppedAtMs > 0) SystemClock.elapsedRealtime() - run.stoppedAtMs else -1}")
                        val result = executeInsertion(outText, preserveImageClipboard)
                        if (result != InjectionResult.Failed) preserveImageClipboard = false
                        runCatching {
                            val diagnostic = PostprocessingDiagnostic.report(
                                version = BuildConfig.VERSION_NAME,
                                timestampMs = System.currentTimeMillis(),
                                formatId = capture.options.selectedFormat.id,
                                requested = if (needsLfm) PostprocessingDiagnostic.Requested.LOCAL
                                    else PostprocessingDiagnostic.Requested.OFF,
                                applied = if (lfmText != null) PostprocessingDiagnostic.Applied.LOCAL_LLM
                                    else PostprocessingDiagnostic.Applied.ORIGINAL,
                                local = null,
                                runtime = if (lfmModelInstalled) "arm64-baseline"
                                    else if (needsLfm) "model-missing" else "not-loaded",
                                postprocessMs = postprocessMs,
                                stopToPublicationMs = run.stoppedAtMs.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() - it },
                                finalText = outText,
                                injection = result,
                                lightTextCleanup = lightCleanupApplied,
                            )
                            prefs.recordPostprocessingDiagnostic(diagnostic,
                                formatRequested = needsLfm)
                        }.onFailure {
                            Log.w(TAG, "event=postprocess_diagnostic outcome=unavailable type=${it.javaClass.simpleName}")
                        }
                        Log.i(TAG, "event=dictation_insert_complete stop_to_insert_ms=${if (run.stoppedAtMs > 0) SystemClock.elapsedRealtime() - run.stoppedAtMs else -1}")
                        injectionFeedbackMessage(result)?.let(::toast)
                    } else if (capture.options.asrMode != DictationAsrMode.STREAMING || r.error != null) {
                        toast("Erreur: ${r.error ?: "vide"}")
                    }
                }
                if (published) completeRunOnMain(run)
            }
        }
    }

    /** Annule l'enregistrement en cours SANS transcrire (ex. 2e tap d'un double-tap). */
    private fun cancelRec(showFeedback: Boolean = true) {
        if (state != State.RECORDING) return
        val run = activeRun ?: return
        run.captureGate.pause()
        asyncDraftPersister.flushNow(rawTranscriptText())
        // CANCELLING blocks a second AudioRecord until the current reader has fully exited.
        run.completion.markWorkerStarted()
        if (!requestCancellation(run, showFeedback)) {
            run.completion.markWorkerDone()
            return
        }
        val recorder = audioRecord
        val recordingThread = recordThread
        val coordinator = RecordingStopCoordinator(
            recordThread = recordingThread,
            stopRecorder = { recorder?.stop() },
            releaseRecorder = { recorder?.release() },
            snapshot = {
                if (audioRecord === recorder) audioRecord = null
                if (recordThread === recordingThread) recordThread = null
                // Discard only once AudioRecord.read() can no longer write to this session.
                asrSession = null
                pcm = null
            },
        )
        thread(name = "dictai-cancel-rec") {
            try {
                when (coordinator.stopJoinRelease(RECORD_STOP_TIMEOUT_MS)) {
                    RecordingStopCoordinator.Result.Stopped -> awaitSessionExit(run)
                    RecordingStopCoordinator.Result.TimedOut -> {
                        Log.w(TAG, "event=audio_cancel outcome=timeout")
                        coordinator.awaitExitThenRelease()
                        awaitSessionExit(run)
                    }
                }
            } finally {
                run.completion.markWorkerDone()
            }
        }
    }

    private fun cancelProcessing() {
        if (state != State.TRANSCRIBING) return
        activeRun?.let(::requestCancellation)
    }

    private fun handleTapDecision(
        decision: DictationTapGestureCoordinator.Decision,
        atMs: Long,
    ) {
        when (NoteInteractionPolicy.tap(purpose, decision.action)) {
            DictationTapGestureCoordinator.Action.START_RECORDING -> startRec()
            DictationTapGestureCoordinator.Action.RESUME_RECORDING -> resumeRec()
            DictationTapGestureCoordinator.Action.STOP_RECORDING -> stopRec()
            DictationTapGestureCoordinator.Action.PAUSE_RECORDING -> pauseRec()
            DictationTapGestureCoordinator.Action.SAVE_AND_CLOSE_NOTE -> archiveOrShowNotes()
            DictationTapGestureCoordinator.Action.CANCEL_RECORDING -> {
                if (state == State.PAUSED || state == State.PAUSING) cancelPausedNote() else cancelRec()
            }
            DictationTapGestureCoordinator.Action.CANCEL_RECORDING_AND_OPEN_APP -> {
                cancelRec()
                openApp()
            }
            DictationTapGestureCoordinator.Action.ARM_PROCESSING_WINDOW -> {
                activeRun?.let { armFinalPublicationWindow(it, atMs) }
            }
            DictationTapGestureCoordinator.Action.CANCEL_PROCESSING -> cancelProcessing()
            DictationTapGestureCoordinator.Action.PROMPT_MIC_SETUP_AND_OPEN_APP -> {
                toast("Ouvre DictAI pour activer le micro")
                openApp()
            }
            DictationTapGestureCoordinator.Action.NONE -> Unit
        }

        decision.timeout?.let { timeout ->
            main.postAtTime(
                {
                    // A Handler callback can be delivered a fraction early on a
                    // busy looper; resolving at the advertised deadline keeps
                    // the single-tap contract deterministic.
                    val now = SystemClock.uptimeMillis().coerceAtLeast(timeout.deadlineMs)
                    handleTapDecision(tapCoordinator.onTimeout(timeout, now), now)
                },
                timeout.deadlineMs,
            )
        }
    }

    private fun requestCancellation(run: ActiveDictationRun, showFeedback: Boolean = true): Boolean {
        if (!isCurrentRun(run)) return false
        run.finalPublication.cancel()
        if (!run.cancellation.cancel()) return false
        setLivePreviewVisible(false)
        setState(State.CANCELLING)
        if (showFeedback) toast("Dictée annulée")
        awaitCancellationCompletion(run)
        return true
    }

    private fun awaitSessionExit(run: ActiveDictationRun) {
        while (!localEngineLifecycle.isDestroyed() && !run.session.cancelAndAwait()) {
            // A cancellation timeout keeps the run busy; retry until the native worker exits.
        }
    }

    private fun awaitCancellationCompletion(run: ActiveDictationRun) {
        if (!run.cancellationWaitStarted.compareAndSet(false, true)) return
        thread(name = "dictai-await-cancel") {
            joinUninterruptibly(run.pauseWorker)
            run.completion.awaitWorkerIfStarted()
            awaitSessionExit(run)
            if (!localEngineLifecycle.isDestroyed()) main.post { completeRunOnMain(run) }
        }
    }

    /** Only the current run may release the busy state; an old worker cannot reset a newer run. */
    private fun completeRunOnMain(run: ActiveDictationRun) {
        formatSession.resetAfterDictation()
        if (localEngineLifecycle.isDestroyed() || activeRun !== run) return
        if (imageDeliveryBusy || hasImageCaptureInFlight()) {
            main.postDelayed({ completeRunOnMain(run) }, 60)
            return
        }
        activeRun = null
        archiveAfterImageDelivery = false
        recoveredDraft = null
        activeNoteId = null
        purpose = DictationPurpose.MESSAGE
        draftStore.clear()
        refreshNoteImages()
        if (asrSession === run.session) asrSession = null
        tapCoordinator.reset()
        setLivePreviewVisible(false)
        setState(State.IDLE)
        run.afterCompletion?.also { run.afterCompletion = null }?.invoke()
    }

    private fun isCurrentRun(run: ActiveDictationRun): Boolean = activeRun === run

    private fun armFinalPublicationWindow(run: ActiveDictationRun, atMs: Long) {
        val window = run.finalPublication.armProcessingTap(atMs)
        main.postAtTime(
            {
                if (isCurrentRun(run) && !localEngineLifecycle.isDestroyed()) {
                    run.finalPublication.release(window, SystemClock.uptimeMillis())
                }
            },
            window.deadlineMs,
        )
    }

    private fun setState(s: State) {
        state = s
        val render = Runnable {
            if (state != s) return@Runnable
            // Le micro a disparu : on signale l'état via la bordure de la pastille.
            // Ambre + plus épais si le micro n'est pas encore armé (setup requis), neutre sinon.
            val px = resources.displayMetrics.density
            (pill?.background as? GradientDrawable)?.setStroke(
                ((if (s == State.MIC_UNARMED) 2f else 1f) * px).toInt(),
                if (s == State.MIC_UNARMED) overlayPalette.red else overlayPalette.inkMuted
            )
            val paused = s == State.PAUSED || s == State.PAUSING
            pauseIndicator?.visibility = if (paused) View.VISIBLE else View.GONE
            wave?.visibility = if (paused) View.INVISIBLE else View.VISIBLE
            stateIndicator?.setVisualState(when (s) {
                State.RECORDING -> OverlayStateIndicatorView.VisualState.RECORDING
                State.PAUSED, State.PAUSING -> OverlayStateIndicatorView.VisualState.PAUSED
                State.TRANSCRIBING -> OverlayStateIndicatorView.VisualState.PROCESSING
                else -> OverlayStateIndicatorView.VisualState.IDLE
            })
            pill?.contentDescription = when (s) {
                State.PAUSED -> if (purpose == DictationPurpose.NOTE) "Note en pause. Appuyer pour dicter dans la note." else "Dictée en pause. Appuyer pour reprendre."
                State.PAUSING -> "Mise en pause de la dictée."
                State.RECORDING -> if (purpose == DictationPurpose.NOTE) "Dictée dans la note. Appuyer pour mettre en pause." else "Dictée de message en cours. Appuyer pour insérer. Glisser vers le bas pour mettre en pause."
                else -> "Appuyer pour dicter. Maintenir jusqu’à la vibration pour déplacer."
            }
            showRecordingPill(s == State.RECORDING)
            // Bordure lumineuse pendant la transcription.
            if (s == State.TRANSCRIBING) loader?.start() else loader?.stop()
            updateNotif()
            refreshNoteImages()
            currentAnchor?.let(::positionLivePanel)
            // Tant qu'une dictée est active, la pastille reste pleinement allumée (jamais de dim).
            if (s == State.IDLE || s == State.MIC_UNARMED) {
                setLivePreviewVisible(false)
                scheduleCollapse()
            }
            else {
                main.removeCallbacks(collapse)
                if (!overlaySuppressed && pillAttached) {
                    container?.animate()?.alpha(1f)?.setDuration(120)?.start()
                }
            }
        }
        if (Looper.myLooper() == main.looper) render.run() else main.post(render)
    }

    private fun overlayWithAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255) and 0xFF) shl 24)

    private fun overlayCardBackground(
        color: Int,
        stroke: Int? = null,
        radiusDp: Float = 24f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * resources.displayMetrics.density
        setColor(color)
        stroke?.let {
            setStroke(resources.displayMetrics.density.toInt().coerceAtLeast(1), it)
        }
    }

    private fun overlayActionBackground(colors: ThemePalette): android.graphics.drawable.RippleDrawable =
        android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(overlayWithAlpha(colors.green, 0x44)),
            overlayCardBackground(colors.raised, radiusDp = 18f),
            null,
        )

    private fun overlayDialogContext(): android.content.Context {
        val mode = ThemeModeStore.read(this)
        val config = Configuration(resources.configuration)
        val mask = Configuration.UI_MODE_NIGHT_MASK
        config.uiMode = (config.uiMode and mask.inv()) or when (mode) {
            ThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
            ThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
            ThemeMode.SYSTEM -> config.uiMode and mask
        }
        return android.view.ContextThemeWrapper(createConfigurationContext(config), R.style.Theme_PhoneWhisper)
    }

    /** Recolours already attached overlay views without recreating the pill or dictation panel. */
    private fun refreshOverlayTheme() {
        val refresh = Runnable {
            val colors = overlayPalette

            pill?.background = overlayCardBackground(colors.surface, colors.stroke, 22f)
            gestureHint?.apply {
                setTextColor(colors.inkMuted)
                background = overlayCardBackground(colors.raised, radiusDp = 22f)
            }
            wave?.setStrokeColor(colors.ink)
            wave?.invalidate()
            pauseIndicator?.setTextColor(colors.pauseInk)

            liveText?.apply {
                setTextColor(colors.ink)
                setHintTextColor(colors.inkMuted)
            }
            livePanelBody?.background = overlayCardBackground(colors.surface, colors.stroke, 24f)
            bubblePointer?.setColors(colors.surface, colors.stroke)
            panelTitle?.setTextColor(colors.ink)
            (panelMoveHandle as? TextView)?.setTextColor(colors.green)
            panelResizeHandles.values.forEach { (it as? TextView)?.setTextColor(colors.green) }

            panelExpandButton?.parent?.let { parent ->
                if (parent is android.view.ViewGroup) {
                    for (index in 0 until parent.childCount) {
                        (parent.getChildAt(index) as? ImageButton)?.apply {
                            imageTintList = ColorStateList.valueOf(colors.ink)
                            background = android.graphics.drawable.RippleDrawable(
                                ColorStateList.valueOf(overlayWithAlpha(colors.green, 0x55)), null, null,
                            )
                        }
                    }
                }
            }

            editorActionsRow?.let { actions ->
                for (index in 0 until actions.childCount) {
                    (actions.getChildAt(index) as? TextView)?.apply {
                        setTextColor(colors.green)
                        background = overlayActionBackground(colors)
                    }
                }
            }
            listOfNotNull(noteBackButton, noteInsertButton, noteDoneButton).forEach { it.setTextColor(colors.green) }

            mediaButtons.forEach { button ->
                button.imageTintList = ColorStateList.valueOf(colors.ink)
                button.background = android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(overlayWithAlpha(colors.green, 0x55)), null, null,
                )
            }
            vocabularyBanner?.apply {
                background = overlayCardBackground(colors.raised, radiusDp = 12f)
                for (index in 0 until childCount) {
                    (getChildAt(index) as? TextView)?.setTextColor(
                        if (getChildAt(index) === vocabularySuggestionText) colors.green else colors.inkMuted,
                    )
                }
            }
            refreshImageStripTheme(colors)
            refreshOverlayMenu(floatingMenu, colors, root = true)
            refreshOverlayDialog(formatDialog, colors)
            refreshOverlayDialog(noteInsertionDialog, colors)
            exportPanel?.refreshTheme(colors)
            // Reapply state-dependent border, visibility and accessibility text after recolour.
            setState(state)
            livePanel?.invalidate()
            container?.invalidate()
        }
        if (Looper.myLooper() == main.looper) refresh.run() else main.post(refresh)
    }

    private fun refreshImageStripTheme(colors: ThemePalette) {
        val group = imageStrip ?: return
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TextView) {
                child.setTextColor(colors.inkMuted)
                continue
            }
            val frame = child as? android.view.ViewGroup ?: continue
            for (badgeIndex in 0 until frame.childCount) {
                (frame.getChildAt(badgeIndex) as? TextView)?.apply {
                    // Number badges sit over arbitrary captured pixels; keep the black/white
                    // treatment together so theme recolouring cannot reduce their contrast.
                    setTextColor(android.graphics.Color.WHITE)
                    setBackgroundColor(0xBB000000.toInt())
                }
            }
        }
    }

    private fun refreshOverlayMenu(view: View?, colors: ThemePalette, root: Boolean = false) {
        view ?: return
        when (val background = view.background) {
            is GradientDrawable -> background.setColor(if (root) colors.surface else colors.raised)
            is android.graphics.drawable.RippleDrawable -> {
                (background.getDrawable(0) as? GradientDrawable)?.setColor(colors.raised)
            }
        }
        if (view is TextView) {
            val sizeSp = view.textSize / resources.displayMetrics.scaledDensity
            view.setTextColor(when {
                sizeSp >= 16f -> colors.ink
                sizeSp <= 12.5f -> colors.green
                else -> colors.inkMuted
            })
        }
        (view as? android.view.ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) refreshOverlayMenu(group.getChildAt(index), colors)
        }
    }

    private fun refreshOverlayDialog(dialog: AlertDialog?, colors: ThemePalette) {
        val window = dialog?.window ?: return
        window.setBackgroundDrawable(overlayCardBackground(colors.surface, colors.stroke, 24f))
        val content = window.decorView.findViewById<android.view.View>(android.R.id.content) ?: return
        retintOverlayDialogView(content, colors)
    }

    private fun retintOverlayDialogView(view: View, colors: ThemePalette) {
        when (view) {
            is EditText -> {
                view.setTextColor(colors.ink)
                view.setHintTextColor(colors.inkMuted)
            }
            is android.widget.Button -> view.setTextColor(colors.green)
            is TextView -> {
                val sizeSp = view.textSize / resources.displayMetrics.scaledDensity
                view.setTextColor(if (sizeSp >= 16f) colors.ink else colors.inkMuted)
            }
        }
        (view as? android.view.ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) retintOverlayDialogView(group.getChildAt(index), colors)
        }
    }

    private fun updateLivePreview(committed: String, tentative: String) {
        val run = activeRun ?: return
        // Update vocabulary cache once per run for the live preview
        vocabularyCache = Vocabulary.corrections(this).map { it.second }
        livePreviewPipeline.submit(committed, tentative)
    }

    private fun renderLivePreview(run: ActiveDictationRun, committed: String, tentative: String) {
        if (!isCurrentRun(run) || localEngineLifecycle.isDestroyed()) return
        val text = listOf(committed.trim(), tentative.trim()).filter { it.isNotEmpty() }.joinToString(" ")
        if (text.isBlank()) return
        run.pendingPreview = committed to tentative
        DictationPreviewPublicationGate.publishIfAllowed(
            isCurrentRun = isCurrentRun(run),
            isRecording = state == State.RECORDING,
            cancellation = run.cancellation,
        ) {
            val display = editableTranscript.updateWithCaret(text, run.formatOptions.language,
                vocabularyCache) { normalizeRecognizedText(it, run.formatOptions) }
            val editor = liveText ?: return@publishIfAllowed
            if (display.text.isNotEmpty()) editor.hint = "Touchez pour corriger pendant la dictée"
            val oldProjection = imageBlockRenderer.read(editor)
            val old = oldProjection.rawText()
            if (old != display.text) {
                updatingLiveText = true
                try {
                    val prefix = old.commonPrefixWith(display.text).length
                    val suffix = old.drop(prefix).commonSuffixWith(display.text.drop(prefix)).length
                    val selectionStart = oldProjection.rawOffsetForEditor(editor.selectionStart.coerceAtLeast(0))
                    val selectionEnd = oldProjection.rawOffsetForEditor(editor.selectionEnd.coerceAtLeast(0))
                    val blocks = oldProjection.blocks.map { block ->
                        val moved = DraftImageContext.move(
                            listOf(DraftImageCapture(block.id, block.rawOffset)),
                            old,
                            display.text,
                        ).single()
                        block.copy(rawOffset = moved.offset)
                    }
                    val nextProjection = TranscriptImageBlocks.fromBlocks(display.text, blocks)
                    val mappedSelection = TranscriptSelectionMapping.afterReplacement(
                        selectionStart, selectionEnd, prefix, old.length - suffix,
                        display.text.length - suffix, display.text.length,
                    )
                    renderTranscriptProjection(
                        nextProjection,
                        mappedSelection?.start,
                        mappedSelection?.end,
                    )
                } finally { updatingLiveText = false }
            }
            asyncDraftPersister.schedule(display.text)
            checkpointMeetingParagraphs(committed)
            setLivePreviewVisible(true)
            // Update tail follower with new caret position from the pipeline result
            tailFollower?.changed()
        }
    }

    private fun checkpointMeetingParagraphs(committed: String) {
        if (!meetingModeActive) return
        val sessionId = activeMeetingSessionId ?: return
        val paragraphs = MeetingAssembler.splitParagraphs(committed)
        if (paragraphs.isEmpty()) return
        thread(name = "dictai-meeting-checkpoint") {
            runCatching {
                meetingSessionStore.saveParagraphs(sessionId, paragraphs)
                val checkpoint = meetingSessionStore.current(sessionId)
                if (checkpoint != null &&
                    checkpoint.paragraphs.size - checkpoint.lastSegmentedParagraph >= MeetingStructuringEngine.WINDOW_SIZE
                ) {
                    meetingEngine.segmentPendingWindowsAsync(this, meetingSessionStore, sessionId)
                }
            }
        }
    }

    private fun finalizeRecoveredMeeting(checkpoint: MeetingCheckpoint) {
        dismissFloatingMenu()
        toast("Finalisation de la réunion récupérée…")
        thread(name = "dictai-meeting-finalize-recovered") {
            val result = runCatching {
                meetingEngine.finalizeMeeting(this, meetingSessionStore, checkpoint.sessionId, checkpoint.paragraphs)
            }.getOrNull()
            main.post {
                if (result != null) {
                    meetingModeActive = false
                    activeMeetingSessionId = null
                    toast("Réunion structurée enregistrée dans Réunions")
                    synchronizedData.invoke()
                } else {
                    toast("Finalisation impossible pour le moment")
                }
            }
        }
    }

    private fun finalizeMeetingRecording(finalParagraphs: List<String>) {
        val sessionId = activeMeetingSessionId ?: return
        thread(name = "dictai-meeting-finalize") {
            val result = runCatching {
                meetingEngine.finalizeMeeting(this, meetingSessionStore, sessionId, finalParagraphs)
            }.getOrNull()
            main.post {
                meetingModeActive = false
                activeMeetingSessionId = null
                if (result != null) {
                    toast("Réunion structurée enregistrée dans Réunions")
                    synchronizedData.invoke()
                }
            }
        }
    }

    /** Keep a correction's caret stable when a later ASR revision replaces the tail. */
    private fun preserveEditorSelection(
        editor: EditText,
        oldStart: Int,
        oldEnd: Int,
        newEnd: Int,
        selectionStart: Int,
        selectionEnd: Int,
    ) {
        TranscriptSelectionMapping.afterReplacement(
            selectionStart, selectionEnd, oldStart, oldEnd, newEnd, editor.length(),
        )?.let { mapped -> runCatching { editor.setSelection(mapped.start, mapped.end) } }
    }

    private fun scrollTranscriptToEnd(run: ActiveDictationRun) {
        if (!isCurrentRun(run) || state != State.RECORDING) return
        tailFollower?.changed()
    }

    private fun updateReturnToTailButtonVisibility() {
        val follower = tailFollower
        val editor = liveText
        if (follower == null || editor == null || returnToTailButton == null) return
        val detached = follower.isDetachedFromTarget
        val anchoredMid = editableTranscript.isAnchoredMidText()
        val show = detached || anchoredMid
        returnToTailButton!!.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun protectedVocabularyTerms(text: String): List<String> = Vocabulary.corrections(this)
        .map { it.second }.filter { it.isNotBlank() && it in text }.distinct().take(64) + NoteImageMarkers.markers(text)

    private fun normalizeRecognizedText(text: String, options: RecordingOptions): String {
        val corrected = Vocabulary.applyCorrections(this, text)
        return NumberFormatting.apply(corrected, options.language, options.numberStyle, protectedVocabularyTerms(corrected))
    }

    private fun scheduleVocabularySuggestion(resetTimer: Boolean = true) {
        if (!resetTimer && vocabularyOffer != null) return
        vocabularyOffer?.let(main::removeCallbacks)
        vocabularyOffer = null
        if (!isTranscriptEditable() || !vocabularyTracker.hasPending) return
        val offer = Runnable {
            vocabularyOffer = null
            val editor = liveText ?: return@Runnable
            if (!isTranscriptEditable()) return@Runnable
            val composing = BaseInputConnection.getComposingSpanStart(editor.text) >= 0
            val projection = imageBlockRenderer.read(editor)
            val suggestion = vocabularyTracker.suggestion(
                projection.rawText(),
                projection.rawOffsetForEditor(editor.selectionStart.coerceAtLeast(0)),
                projection.rawOffsetForEditor(editor.selectionEnd.coerceAtLeast(0)),
                composing,
                SystemClock.elapsedRealtime(),
            )
            val previous = vocabularySuggestion
            vocabularySuggestion = suggestion
            vocabularySuggestionText?.text = suggestion?.let { "Enregistrer dans le vocabulaire\n« ${it.from} » → « ${it.to} »" }.orEmpty()
            setVocabularySuggestionVisible(suggestion != null)
            if (suggestion != null && (suggestion != previous || vocabularyDismiss == null)) {
                vocabularyDismiss?.let(main::removeCallbacks)
                vocabularyDismiss = Runnable { resetVocabularyLearning() }.also { main.postDelayed(it, 12_000L) }
            }
            if (composing && suggestion == null) scheduleVocabularySuggestion()
        }
        vocabularyOffer = offer
        main.postDelayed(offer, vocabularyTracker.settleDelayMillis)
    }

    private fun setVocabularySuggestionVisible(visible: Boolean) {
        vocabularyBanner?.visibility = if (visible && !panelCompact) View.VISIBLE else View.GONE
        // Reuse the media toolbar's row: the offer stays reachable in a small overlay without
        // covering the corrected text, resizing the editor or moving the caret under the finger.
        mediaToolbar?.visibility = if (panelCompact || visible) View.GONE else View.VISIBLE
    }

    private fun resetVocabularyLearning() {
        vocabularyOffer?.let(main::removeCallbacks)
        vocabularyOffer = null
        vocabularyDismiss?.let(main::removeCallbacks)
        vocabularyDismiss = null
        vocabularyTracker.reset()
        vocabularySuggestion = null
        setVocabularySuggestionVisible(false)
    }

    private fun saveVocabularySuggestion() {
        val suggestion = vocabularySuggestion ?: return
        val editor = liveText ?: return
        val projection = imageBlockRenderer.read(editor)
        val raw = projection.rawText()
        val start = projection.rawOffsetForEditor(editor.selectionStart.coerceAtLeast(0))
        val end = projection.rawOffsetForEditor(editor.selectionEnd.coerceAtLeast(0))
        val current = vocabularyTracker.suggestion(raw, start, end,
            BaseInputConnection.getComposingSpanStart(editor.text) >= 0, SystemClock.elapsedRealtime())
        if (current != suggestion || !vocabularyTracker.consume(suggestion, raw)) {
            resetVocabularyLearning()
            return
        }
        when (Vocabulary.addCorrection(this, suggestion.from, suggestion.to)) {
            Vocabulary.AddResult.ADDED -> toast("Correction enregistrée dans Mon vocabulaire.")
            Vocabulary.AddResult.ALREADY_PRESENT -> toast("Cette correction est déjà enregistrée.")
            Vocabulary.AddResult.CONFLICT -> toast("Une correction existe déjà pour ce mot. Modifiez-la dans Mon vocabulaire.")
            Vocabulary.AddResult.INVALID -> toast("Cette correction ne peut pas être enregistrée.")
        }
        resetVocabularyLearning()
    }

    private fun setLivePreviewVisible(requested: Boolean) {
        val show = requested && !panelHidden && !captureWindowsHidden
        val panel = livePanel ?: return
        if (livePreviewVisible == show && panel.visibility == if (show) View.VISIBLE else View.GONE) return
        livePreviewVisible = show
        panel.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) {
            cancelPanelTransition()
            releaseTranscriptFocus()
            return
        }
        if (overlaySuppressed || !pillAttached) return

        val panelParams = liveParams ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (!livePanelAdded) {
            try {
                wm.addView(panel, panelParams)
                livePanelAdded = true
            } catch (e: Exception) {
                Log.w(TAG, "add live panel echec: ${e.javaClass.simpleName}")
                livePreviewVisible = false
                panel.visibility = View.GONE
                return
            }
        }
        positionLivePanel(currentAnchor ?: return)
    }

    private fun releaseTranscriptFocus() {
        val panel = livePanel ?: return
        keyboardInset = 0
        lastPanelScreen = null
        liveText?.endEditing()
        panel.windowToken?.let { token ->
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(token, 0)
        }
        liveParams?.let { it.flags = it.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE }
        if (livePanelAdded) runCatching {
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(panel, liveParams)
        }
    }

    private fun screenRect(): Rect = try {
        val metrics = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout(),
        )
        Rect(
            bounds.left + insets.left,
            bounds.top + insets.top,
            (bounds.width() - insets.left - insets.right).coerceAtLeast(1),
            (bounds.height() - insets.top - insets.bottom).coerceAtLeast(1),
        )
    } catch (_: Exception) {
        Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    }

    private fun pillRect(lp: WindowManager.LayoutParams): Rect = Rect(lp.x, lp.y, lp.width, lp.height)

    /** Resolve the IME top in display coordinates before placing the overlay panel. */
    private fun screenAboveKeyboard(fullScreen: Rect): Rect {
        var imeTop: Int? = null
        try {
            val metrics = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics
            val imeBottom = metrics.windowInsets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            if (imeBottom > 0) imeTop = metrics.bounds.bottom - imeBottom
        } catch (_: Throwable) {
            // The visible display frame below remains the OEM fallback.
        }
        val visibleFrameBottom = livePanel?.let { panel ->
            val frame = android.graphics.Rect()
            panel.getWindowVisibleDisplayFrame(frame)
            frame.bottom.takeIf { it > fullScreen.y && it < fullScreen.bottom }
        }
        return OverlayPlacement.screenAboveKeyboard(fullScreen, imeTop, visibleFrameBottom)
    }

    /** Keep the transcript area usable when the IME leaves only a short panel. */
    private fun layoutTranscriptRows(panelHeight: Int, dp: Float) {
        val toolbarHeight = (48 * dp).toInt()
        // Keep a single toolbar header so the compact overlay leaves room for the editor.
        val formatHeight = 0
        val mediaHeight = (48 * dp).toInt()
        val actionsHeight = if (purpose == DictationPurpose.NOTE) (48 * dp).toInt() else 0
        val minimumTextHeight = maxOf((72 * dp).toInt(), (liveText?.lineHeight ?: (20 * dp).toInt()) * 2 + (20 * dp).toInt())
        val layout = OverlayPlacement.transcriptPanelLayout(
            panelHeight, toolbarHeight, formatHeight, mediaHeight, actionsHeight, minimumTextHeight,
        )
        panelCompact = layout.compact

        val suggestion = vocabularySuggestion != null
        mediaToolbar?.visibility = if (layout.showMedia && !suggestion) View.VISIBLE else View.GONE
        vocabularyBanner?.visibility = if (layout.showMedia && suggestion) View.VISIBLE else View.GONE

        val actions = editorActionsRow
        val showActions = purpose == DictationPurpose.NOTE && layout.showActions
        actions?.visibility = if (showActions) View.VISIBLE else View.GONE
        val showMedia = layout.showMedia
        val bottomBarHeight = (if (showMedia) mediaHeight else 0) + (if (showActions) actionsHeight else 0)
        if (showActions) {
            (actions?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val top = panelHeight - bottomBarHeight
                if (lp.topMargin != top || lp.bottomMargin != 0) {
                    lp.topMargin = top
                    lp.bottomMargin = 0
                    actions.layoutParams = lp
                }
            }
        }

        val mediaTop = panelHeight - mediaHeight
        listOfNotNull(mediaToolbar, vocabularyBanner).forEach { row ->
            (row.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != mediaTop || lp.bottomMargin != 0) {
                    lp.topMargin = mediaTop
                    lp.bottomMargin = 0
                    row.layoutParams = lp
                }
            }
        }

        (liveScroll?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val top = toolbarHeight
            if (lp.topMargin != top || lp.bottomMargin != bottomBarHeight) {
                lp.topMargin = top
                lp.bottomMargin = bottomBarHeight
                liveScroll?.layoutParams = lp
            }
        }

        // The corner handles sit in the reduced panel's edge bands. Keep editor content out of
        // those bands so a drag beginning at a corner cannot steal a text-selection gesture.
        val handleGutter = if (!panelExpanded) (36 * dp).toInt() else (12 * dp).toInt()
        val bottomPadding = if (!panelExpanded) maxOf((36 * dp).toInt(), (10 * dp).toInt()) else (10 * dp).toInt()
        liveScroll?.setPadding(handleGutter, 0, handleGutter, bottomPadding)

        // Keep corner resize targets in dedicated gutters. The toolbar owns the upper corners
        // (move/state/reset/expand/hide) and the media/actions rows own the lower corners; a
        // handle laid directly on either row would steal those buttons' touch targets.
        val topGutter = toolbarHeight
        val bottomGutter = maxOf(bottomBarHeight, toolbarHeight)
        val handleHeight = min(
            (36 * dp).toInt(),
            ((panelHeight - topGutter - bottomGutter).coerceAtLeast(0) / 2),
        )
        val handlesVisible = handleHeight > 0 && livePreviewVisible && !panelExpanded && exportPanel == null
        panelResizeHandles.forEach { (handle, view) ->
            (view.layoutParams as? FrameLayout.LayoutParams)?.apply {
                val topHandle = handle == PanelResizeHandle.TOP_LEFT || handle == PanelResizeHandle.TOP_RIGHT
                topMargin = if (topHandle) topGutter else 0
                bottomMargin = if (topHandle) 0 else bottomGutter
                height = handleHeight
                view.layoutParams = this
                view.visibility = if (handlesVisible) View.VISIBLE else View.GONE
            }
        }
    }

    private fun repositionPanelIfVisibleScreenChanged() {
        val anchor = currentAnchor ?: return
        val nextScreen = screenAboveKeyboard(screenRect())
        if (nextScreen != lastPanelScreen) positionLivePanel(anchor)
    }

    /**
     * Keep the panel's pointer aimed at the pill that is really on screen. Overlay windows using
     * ADJUST_NOTHING can leave the pill below an opened IME, so temporarily lift that same window
     * instead of feeding positionLivePanel a fabricated rectangle. The user's anchor is restored
     * when the safe display returns and is never overwritten by this temporary adjustment.
     */
    private fun pillRectForPanel(fullScreen: Rect, screen: Rect): Rect {
        val lp = params ?: return Rect(0, 0, 0, 0)
        val pill = Rect(lp.x, lp.y, lp.width, lp.height)
        if (overlaySuppressed || !pillAttached) return pill
        val keyboardVisible = screen.bottom < fullScreen.bottom
        val needsLift = pill.bottom > screen.bottom && keyboardVisible
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val view = container
        if (needsLift) {
            if (pillPositionBeforeKeyboard == null) pillPositionBeforeKeyboard = Point(lp.x, lp.y)
            val liftedY = (screen.bottom - lp.height).coerceAtLeast(screen.y)
            if (lp.y != liftedY) {
                lp.y = liftedY
                if (view != null) runCatching { wm.updateViewLayout(view, lp) }
            }
        } else if (!keyboardVisible) {
            val previous = pillPositionBeforeKeyboard
            if (previous != null) {
                val restored = OverlayPlacement.clampPill(
                    previous,
                    Rect(0, 0, lp.width, lp.height),
                    fullScreen,
                )
                if (lp.x != restored.x || lp.y != restored.y) {
                    lp.x = restored.x
                    lp.y = restored.y
                    if (view != null) runCatching { wm.updateViewLayout(view, lp) }
                }
                pillPositionBeforeKeyboard = null
            }
        }
        return Rect(lp.x, lp.y, lp.width, lp.height)
    }

    private fun panelGeometry(): OverlayPanelGeometry {
        val dp = resources.displayMetrics.density
        return OverlayPanelGeometry(
            minWidth = (240 * dp).toInt().coerceAtLeast(1),
            minHeight = (160 * dp).toInt().coerceAtLeast(1),
            maxWidthFraction = .92f,
            maxHeightFraction = .75f,
            gap = (12 * dp).toInt().coerceAtLeast(1),
        )
    }

    /** Load the user's reduced rectangle in the current safe viewport, including an IME resize. */
    private fun reducedPanelRectFor(
        screen: Rect,
        pill: Rect,
        geometry: OverlayPanelGeometry,
    ): Rect? {
        if (!customPanelPlacement) return null
        val saved = panelPrefs.load()
        val previousScreen = reducedPanelRectScreen
        val current = reducedPanelRect
        val next = when {
            current == null && saved != null -> geometry.denormalize(saved, screen, pill)
            current == null -> return null
            previousScreen == null || previousScreen == screen -> geometry.bound(current, screen, pill)
            else -> geometry.denormalize(
                saved ?: geometry.normalize(current, previousScreen),
                screen,
                pill,
            )
        }
        reducedPanelRect = next
        reducedPanelRectScreen = screen
        return next
    }

    /** Apply a reduced rectangle while keeping its decorative pointer inside the same viewport. */
    private fun applyReducedPanelRect(
        screen: Rect,
        pill: Rect,
        geometry: OverlayPanelGeometry,
        pointerLength: Int,
        dp: Float,
    ): Boolean {
        val panel = livePanel ?: return false
        val panelParams = liveParams ?: return false
        val raw = reducedPanelRectFor(screen, pill, geometry) ?: return false
        var body = raw
        var edge = geometry.pointerEdge(body, pill)
        repeat(2) {
            val safePointerLength = geometry.pointerLengthInside(body, edge, screen, pointerLength)
            body = geometry.reservePointer(body, edge, screen, safePointerLength)
            body = geometry.bound(body, screen, pill)
            edge = geometry.pointerEdge(body, pill)
        }
        val safePointerLength = geometry.pointerLengthInside(body, edge, screen, pointerLength)
        reducedPanelRect = body
        val bounds = OverlayPlacement.bubbleEnvelope(body, edge, safePointerLength).window
        applyPanelBounds(panel, panelParams, bounds, edge, safePointerLength, dp)
        return true
    }

    private fun panelBodyFromCurrentLayout(): Rect? = panelBodyRect ?: run {
        val window = liveParams ?: return null
        val body = livePanelBody ?: return null
        val layout = body.layoutParams as? FrameLayout.LayoutParams ?: return null
        Rect(
            window.x + layout.leftMargin,
            window.y + layout.topMargin,
            layout.width.coerceAtLeast(1),
            layout.height.coerceAtLeast(1),
        )
    }

    private fun beginPanelGesture(rawX: Float, rawY: Float, handle: PanelResizeHandle?): Boolean {
        if (panelExpanded || !livePreviewVisible || exportPanel != null) return false
        val panel = panelBodyFromCurrentLayout() ?: return false
        val screen = screenAboveKeyboard(screenRect())
        val pill = pillRectForPanel(screenRect(), screen)
        val geometry = panelGeometry()
        if (!customPanelPlacement) customPanelPlacement = true
        reducedPanelRect = geometry.bound(reducedPanelRect ?: panel, screen, pill)
        reducedPanelRectScreen = screen
        panelGestureStartRect = reducedPanelRect
        panelGestureStartScreen = screen
        panelGestureStartX = rawX
        panelGestureStartY = rawY
        panelGestureLastX = rawX
        panelGestureLastY = rawY
        panelGestureHandle = handle
        return true
    }

    private fun updatePanelGesture(rawX: Float, rawY: Float): Boolean {
        val start = panelGestureStartRect ?: return false
        val screen = screenAboveKeyboard(screenRect())
        val pill = pillRectForPanel(screenRect(), screen)
        val dx = rawX - panelGestureLastX
        val dy = rawY - panelGestureLastY
        panelGestureLastX = rawX
        panelGestureLastY = rawY
        val geometry = panelGeometry()
        val current = reducedPanelRect ?: start
        reducedPanelRect = if (panelGestureHandle == null) {
            geometry.move(current, dx, dy, screen, pill)
        } else {
            geometry.resize(current, panelGestureHandle!!, dx, dy, screen, pill)
        }
        reducedPanelRectScreen = screen
        applyReducedPanelRect(
            screen,
            pill,
            geometry,
            bubblePointerLength,
            resources.displayMetrics.density,
        )
        return true
    }

    private fun endPanelGesture(cancel: Boolean) {
        val start = panelGestureStartRect
        val screen = screenAboveKeyboard(screenRect())
        val pill = pillRectForPanel(screenRect(), screen)
        val geometry = panelGeometry()
        if (cancel && start != null) {
            reducedPanelRect = start
            reducedPanelRectScreen = panelGestureStartScreen ?: screen
            applyReducedPanelRect(
                screen,
                pill,
                geometry,
                bubblePointerLength,
                resources.displayMetrics.density,
            )
        } else {
            reducedPanelRect?.let { panelPrefs.save(geometry.normalize(it, screen)) }
        }
        panelGestureStartRect = null
        panelGestureStartScreen = null
        panelGestureLastX = 0f
        panelGestureLastY = 0f
        panelGestureHandle = null
    }

    private fun resetPanelPlacement() {
        if (panelExpanded) return
        customPanelPlacement = false
        reducedPanelRect = null
        reducedPanelRectScreen = null
        panelGestureStartRect = null
        panelGestureStartScreen = null
        panelGestureLastX = 0f
        panelGestureLastY = 0f
        panelGestureHandle = null
        panelPrefs.clear()
        currentAnchor?.let(::positionLivePanel)
    }

    private fun updatePanelAffordances() {
        val visible = livePreviewVisible && !panelExpanded && exportPanel == null
        panelMoveHandle?.visibility = if (visible) View.VISIBLE else View.GONE
        panelResizeHandles.values.forEach { handle -> handle.visibility = if (visible) View.VISIBLE else View.GONE }
    }

    private fun positionLivePanel(anchor: Anchor) {
        val panel = livePanel ?: return
        val panelParams = liveParams ?: return
        if (!livePanelAdded || overlaySuppressed || !pillAttached) return
        val dp = resources.displayMetrics.density
        val fullScreen = screenRect()
        val screen = screenAboveKeyboard(fullScreen)
        val screenChanged = screen != lastPanelScreen
        lastPanelScreen = screen
        val inNote = purpose == DictationPurpose.NOTE
        panelTitle?.apply {
            text = if (inNote) "Note" else "Dictée"
            contentDescription = text
        }
        noteInsertButton?.visibility = if (inNote) View.VISIBLE else View.GONE
        noteBackButton?.visibility = if (inNote) View.VISIBLE else View.GONE
        noteDoneButton?.visibility = if (inNote) View.VISIBLE else View.GONE
        noteBackButton?.contentDescription = "Retour aux notes en conservant les modifications"
        listOfNotNull(noteBackButton, noteInsertButton, noteDoneButton).forEach {
            it.isEnabled = isTranscriptEditable()
            it.alpha = if (it.isEnabled) 1f else .45f
        }
        panelExpandButton?.setImageResource(if (panelExpanded) R.drawable.ic_panel_restore else R.drawable.ic_panel_expand)
        panelExpandButton?.contentDescription = if (panelExpanded) "Réduire le panneau" else "Agrandir le panneau"
        val actualPill = pillRectForPanel(fullScreen, screen)
        val pointerLength = bubblePointerLength.coerceAtMost((12 * dp).toInt().coerceAtLeast(0))
        val panelGap = maxOf((6 * dp).toInt(), pointerLength + (2 * dp).toInt())
        val desiredWidth = ((if (panelExpanded) 600 else 312) * dp).toInt()
        val desiredHeight = if (panelExpanded) (screen.height - (12 * dp).toInt()).coerceAtLeast(1) else
            (liveText?.lineHeight ?: 20) * 4 + (188 * dp).toInt()
        updatePanelAffordances()
        if (!panelExpanded && customPanelPlacement) {
            cancelPanelTransition()
            if (applyReducedPanelRect(screen, actualPill, panelGeometry(), pointerLength, dp)) return
        }
        val edge = OverlayPlacement.viablePanelEdge(
            anchor.edge, actualPill, screen, desiredWidth, desiredHeight, panelGap,
        )
        val bodyBounds = OverlayPlacement.panelBounds(
            edge,
            actualPill,
            screen,
            desiredWidth,
            desiredHeight,
            panelGap,
        )
        val bounds = OverlayPlacement.bubbleEnvelope(bodyBounds, edge, pointerLength).window
        val edgeChanged = panelEdge != null && panelEdge != edge
        val pointerTargetX = (actualPill.centerX - bounds.x).toFloat()
        val pointerTargetY = (actualPill.centerY - bounds.y).toFloat()
        val pointerChanged = bubblePointerTargetX != pointerTargetX || bubblePointerTargetY != pointerTargetY
        val boundsChanged = panelParams.x != bounds.x || panelParams.y != bounds.y ||
            panelParams.width != bounds.width || panelParams.height != bounds.height
        if (!screenChanged && panelTransitionAnimator != null && panelTransitionTarget == bounds && !pointerChanged) {
            // launchNoteExport adds its child after the first reposition. Keep the
            // already running resize instead of snapping to the same target.
            panelTransitionRequested = false
            return
        }
        if (screenChanged || boundsChanged || pointerChanged || edgeChanged) {
            val animate = panelTransitionRequested && boundsChanged && !edgeChanged &&
                panel.visibility == View.VISIBLE && livePanelAdded && panelAnimationsAllowed()
            panelTransitionRequested = false
            if (animate) {
                animatePanelBounds(panel, panelParams, bounds, edge, pointerLength, dp)
            } else {
                cancelPanelTransition()
                applyPanelBounds(panel, panelParams, bounds, edge, pointerLength, dp)
            }
        }
    }

    /** Apply panel geometry in one place so repositioning can cancel a transition safely. */
    private fun applyPanelBounds(
        panel: View,
        panelParams: WindowManager.LayoutParams,
        bounds: Rect,
        edge: Edge,
        pointerLength: Int,
        dp: Float,
    ) {
        panelParams.x = bounds.x
        panelParams.y = bounds.y
        panelParams.width = bounds.width
        panelParams.height = bounds.height
        val envelope = OverlayPlacement.bubbleEnvelope(
            Rect(0, 0,
                when (edge) {
                    Edge.LEFT, Edge.RIGHT -> (bounds.width - pointerLength).coerceAtLeast(1)
                    else -> bounds.width
                },
                when (edge) {
                    Edge.TOP, Edge.BOTTOM -> (bounds.height - pointerLength).coerceAtLeast(1)
                    else -> bounds.height
                }),
            edge,
            pointerLength,
        )
        val bodyLayout = livePanelBody?.layoutParams as? FrameLayout.LayoutParams
        bodyLayout?.apply {
            width = when (edge) {
                Edge.LEFT, Edge.RIGHT -> (bounds.width - pointerLength).coerceAtLeast(1)
                else -> bounds.width
            }
            height = when (edge) {
                Edge.TOP, Edge.BOTTOM -> (bounds.height - pointerLength).coerceAtLeast(1)
                else -> bounds.height
            }
            leftMargin = envelope.bodyOffsetX
            topMargin = envelope.bodyOffsetY
            livePanelBody?.layoutParams = this
        }
        panelBodyRect = Rect(
            bounds.x + envelope.bodyOffsetX,
            bounds.y + envelope.bodyOffsetY,
            bodyLayout?.width?.coerceAtLeast(1) ?: bounds.width,
            bodyLayout?.height?.coerceAtLeast(1) ?: bounds.height,
        )
        val pointerTargetX = params?.let { it.x + it.width / 2 - bounds.x }?.toFloat() ?: 0f
        val pointerTargetY = params?.let { it.y + it.height / 2 - bounds.y }?.toFloat() ?: 0f
        bubblePointer?.setGeometry(
            edge = edge,
            bodyOffsetX = envelope.bodyOffsetX,
            bodyOffsetY = envelope.bodyOffsetY,
            bodyWidth = bodyLayout?.width ?: bounds.width,
            bodyHeight = bodyLayout?.height ?: bounds.height,
            pointerLength = pointerLength,
            targetX = pointerTargetX,
            targetY = pointerTargetY,
        )
        bubblePointerTargetX = pointerTargetX
        bubblePointerTargetY = pointerTargetY
        panelEdge = edge
        layoutTranscriptRows(
            when (edge) {
                Edge.TOP, Edge.BOTTOM -> (bounds.height - pointerLength).coerceAtLeast(1)
                else -> bounds.height
            },
            dp,
        )
        if (livePanelAdded) try { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(panel, panelParams) } catch (_: Exception) {}
    }

    private fun animatePanelBounds(
        panel: View,
        panelParams: WindowManager.LayoutParams,
        target: Rect,
        edge: Edge,
        pointerLength: Int,
        dp: Float,
    ) {
        val from = Rect(panelParams.x, panelParams.y, panelParams.width, panelParams.height)
        val to = target.copy()
        cancelPanelTransition()
        val animator = ValueAnimator.ofFloat(0f, 1f)
        panelTransitionAnimator = animator
        panelTransitionTarget = to
        panel.alpha = 0.88f
        animator.duration = 180L
        animator.addUpdateListener { valueAnimator ->
            if (panelTransitionAnimator !== animator || !livePanelAdded || panel.visibility != View.VISIBLE) return@addUpdateListener
            val fraction = valueAnimator.animatedFraction
            applyPanelBounds(
                panel,
                panelParams,
                Rect(
                    lerp(from.x, to.x, fraction),
                    lerp(from.y, to.y, fraction),
                    lerp(from.width, to.width, fraction),
                    lerp(from.height, to.height, fraction),
                ),
                edge,
                pointerLength,
                dp,
            )
            panel.alpha = 0.88f + 0.12f * fraction
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (panelTransitionAnimator !== animator) return
                panelTransitionAnimator = null
                panelTransitionTarget = null
                if (livePanelAdded) applyPanelBounds(panel, panelParams, to, edge, pointerLength, dp)
                panel.alpha = 1f
            }

            override fun onAnimationCancel(animation: Animator) {
                if (panelTransitionAnimator === animator) {
                    panelTransitionAnimator = null
                    panelTransitionTarget = null
                    panel.alpha = 1f
                }
            }
        })
        animator.start()
    }

    private fun cancelPanelTransition() {
        panelTransitionRequested = false
        panelTransitionAnimator?.cancel()
        panelTransitionAnimator = null
        panelTransitionTarget = null
        livePanel?.alpha = 1f
    }

    private fun requestPanelTransition() {
        panelTransitionRequested = true
    }

    private fun panelAnimationsAllowed(): Boolean = runCatching {
        android.provider.Settings.Global.getFloat(
            contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) > 0f
    }.getOrDefault(true)

    private fun lerp(start: Int, end: Int, fraction: Float): Int =
        (start + (end - start) * fraction).toInt()

    private fun updatePillLayout(anchorForPanel: Anchor? = currentAnchor) {
        if (overlaySuppressed || !pillAttached) return
        val lp = params ?: return
        val view = container ?: return
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, lp) } catch (_: Exception) {}
        anchorForPanel?.let(::positionLivePanel)
    }

    /** La pastille est permanente : on anime juste l'onde pendant l'enregistrement, calme sinon. */
    private fun showRecordingPill(recording: Boolean) {
        if (recording) wave?.start()
        else { wave?.stop(); wave?.settle() }
    }

    private fun vibrate(ms: Long) {
        // Défensif : une vibration ne doit JAMAIS crasher l'enregistrement
        // (ex: SecurityException si permission absente, ou vibreur indispo).
        try {
            val v = if (Build.VERSION.SDK_INT >= 31)
                getSystemService(VibratorManager::class.java).defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (t: Throwable) {
            Log.w(TAG, "vibrate indispo: ${t.javaClass.simpleName}")
        }
    }

    // ---- Bouton : drag + long-press + position memorisee + repli bord ----

    private val collapse = Runnable {
        if (!overlaySuppressed && pillAttached) container?.animate()?.alpha(0.4f)?.setDuration(200)?.start()
    }
    private fun scheduleCollapse() {
        main.removeCallbacks(collapse)
        // Dim auto seulement au repos : jamais pendant enregistrement / transcription.
        if (!overlaySuppressed && pillAttached && (state == State.IDLE || state == State.MIC_UNARMED)) {
            main.postDelayed(collapse, 3000)
        }
    }
    private fun wake() {
        if (overlaySuppressed || !pillAttached) return
        container?.animate()?.alpha(1f)?.setDuration(120)?.start()
        scheduleCollapse()
    }

    private fun showButton() {
        if (container != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Log.w(TAG, "overlay non accorde -> pas de bouton")
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density
        // Le bouton EST la pastille d'ondulation (plus aucun logo micro). Court horizontalement.
        val pillW = (74 * dp).toInt()
        val pillH = (44 * dp).toInt()
        baseButtonW = pillW
        baseButtonH = pillH
        // Pastille : rounded-rect blanc cassé + onde cursive, TOUJOURS visible (= le bouton).
        // Au repos l'onde est calme (figée), pendant l'enregistrement elle réagit à la voix.
        // Onde : pleine largeur, SANS padding → les ondulations touchent les bords blancs.
        val waveView = CursiveWaveView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, (32 * dp).toInt(), Gravity.CENTER
            )
        }
        // Bordure lumineuse de chargement (cachée au repos).
        val loaderView = LoadingBorderView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val pillView = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22 * dp
                setColor(overlayPalette.surface)
                setStroke(1, overlayPalette.stroke)
            }
            elevation = 4 * dp
            setPadding(0, 0, 0, 0)
            addView(waveView)
            addView(loaderView)
            pauseIndicator = TextView(this@OverlayService).apply {
                text = "Ⅱ"
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(overlayPalette.pauseInk)
                visibility = View.GONE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(pauseIndicator, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        }

        val gestureHint = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(overlayPalette.inkMuted)
            background = GradientDrawable().apply {
                cornerRadius = 22 * dp
                setColor(overlayPalette.raised)
            }
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        this.gestureHint = gestureHint
        pillView.addView(gestureHint, FrameLayout.LayoutParams(-1, -1))

        val liveView = object : OverlayTranscriptEditor(this@OverlayService) {
            override fun onSelectionChanged(start: Int, end: Int) {
                super.onSelectionChanged(start, end)
                if (liveText === this && !updatingLiveText && !liveEditorChanging && isTranscriptEditable()) {
                    tailFollower?.userInteraction()
                    val projection = imageBlockRenderer.read(this)
                    vocabularyTracker.onSelectionChanged(
                        projection.rawText(),
                        projection.rawOffsetForEditor(start),
                        projection.rawOffsetForEditor(end),
                    )
                    scheduleVocabularySuggestion(resetTimer = false)
                }
            }
        }.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(overlayPalette.ink)
            background = null
            setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt())
            hint = "Touchez pour corriger pendant la dictée"
            setHintTextColor(overlayPalette.inkMuted)
            canEdit = { isTranscriptEditable() }
            imageBlockAtEditorOffset = { offset -> imageBlockRenderer.blockAtEditorOffset(this, offset)?.id }
            imageBlockRange = { blockId -> imageBlockRenderer.blockRange(this, blockId) }
            moveImageBlockToEditorOffset = { blockId, editorOffset ->
                val projection = imageBlockRenderer.read(this)
                val caret = projection.caretForEditor(editorOffset)
                val moved = TranscriptImageBlocks.moveToCaret(projection, blockId, caret)
                if (moved == projection) false else {
                    val movedBlock = moved.blocks.firstOrNull { it.id == blockId }
                    val afterBlock = movedBlock?.let {
                        TranscriptImageCaret(
                            it.rawOffset,
                            moved.blocks.takeWhile { candidate -> candidate.id != it.id }
                                .count { candidate -> candidate.rawOffset == it.rawOffset } + 1,
                        )
                    }
                    renderTranscriptProjection(moved, caret = afterBlock)
                    persistDraft(moved.rawText())
                    tailFollower?.changed()
                    true
                }
            }
            onProtectedImageClipboard = { toast("Pour déplacer une image, faites un appui long puis glissez-la au curseur.") }
            acquireWindow = {
                if (!overlaySuppressed && livePanelAdded) {
                    liveParams?.let { layout ->
                        if (layout.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0) {
                            layout.flags = layout.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                            runCatching { wm.updateViewLayout(this@OverlayService.livePanel, layout) }
                        }
                    }
                }
            }
            finishEditing = { releaseTranscriptFocus() }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    liveEditorChanging = true
                    if (!updatingLiveText && isTranscriptEditable()) {
                        tailFollower?.userInteraction()
                        val oldProjection = imageBlockRenderer.read(this@apply)
                        imageIdsBeforeTextEdit = oldProjection.blocks.flatMap { it.images }.map { it.id }.toSet()
                        val raw = oldProjection.rawText()
                        val rawStart = TranscriptImageBlocks.rawText(s?.subSequence(0, start.coerceIn(0, s.length)) ?: "").length
                        val rawCount = TranscriptImageBlocks.rawText(s?.subSequence(start.coerceIn(0, s.length),
                            (start + count).coerceIn(0, s.length)) ?: "").length
                        vocabularyTracker.beforeChange(raw, rawStart, rawCount, after,
                            oldProjection.rawOffsetForEditor(selectionStart), oldProjection.rawOffsetForEditor(selectionEnd))
                        vocabularySuggestion = null
                        vocabularyDismiss?.let(main::removeCallbacks)
                        vocabularyDismiss = null
                        setVocabularySuggestionVisible(false)
                    }
                }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!updatingLiveText && isTranscriptEditable()) {
                        invalidateNoteInsertion()
                        val projection = imageBlockRenderer.read(this@apply)
                        val raw = projection.rawText()
                        editableTranscript.edit(raw)
                        if (recoveredDraft != null) recoveredDraft = raw
                        persistDraft(raw)
                        val visibleImageIds = projection.blocks.flatMap { it.images }.map { it.id }.toSet()
                        if (visibleImageIds != imageIdsBeforeTextEdit) refreshNoteImages()
                        imageIdsBeforeTextEdit = visibleImageIds
                        if (s?.contains(TranscriptImageBlocks.OBJECT_REPLACEMENT) == true &&
                            projection.editorText != s.toString()) {
                            val selection = projection.caretForEditor(selectionEnd.coerceAtLeast(0))
                            post { if (!updatingLiveText) renderTranscriptProjection(projection, selection.rawOffset, selection.rawOffset) }
                        }
                    }
                }
                override fun afterTextChanged(s: Editable?) {
                    if (!updatingLiveText && isTranscriptEditable()) {
                        vocabularyTracker.afterChange(TranscriptImageBlocks.rawText(s ?: ""), SystemClock.elapsedRealtime())
                    } else vocabularyTracker.onProgrammaticTextChanged(TranscriptImageBlocks.rawText(s ?: ""))
                    liveEditorChanging = false
                    scheduleVocabularySuggestion(resetTimer = !updatingLiveText)
                }
            })
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> tailFollower?.touch(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tailFollower?.touch(false)
                }
                false
            }
            textSize = 16f
            includeFontPadding = false
            gravity = Gravity.START
            setLineSpacing(4 * dp, 1.0f)
        }
        val panelHPadding = (20 * dp).toInt()
        val safeScreen = screenRect()
        livePanelW = min((312 * dp).toInt(), (safeScreen.width - (16 * dp).toInt()).coerceAtLeast(1))
        livePanelH = liveView.lineHeight * 3 + panelHPadding
        val scroll = object : ScrollView(this) {
            override fun requestChildRectangleOnScreen(child: View, rectangle: android.graphics.Rect, immediate: Boolean): Boolean {
                if (tailFollower?.followsTail == true) return false
                return super.requestChildRectangleOnScreen(child, rectangle, immediate)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> tailFollower?.touch(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tailFollower?.touch(false)
                }
                false
            }
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), (10 * dp).toInt())
            addView(liveView, FrameLayout.LayoutParams(-1, -2))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> tailFollower?.resized() }
        }
        tailFollower = TranscriptTailFollower(
            liveView, scroll,
            editing = { liveView.isEditing },
            enabled = { state == State.RECORDING && activeRun != null },
            getCaretLineY = {
                val layout = liveView.layout
                if (layout == null) return@TranscriptTailFollower (liveView.bottom + scroll.paddingBottom - scroll.height).coerceAtLeast(0)
                val line = layout.getLineForOffset(liveView.selectionEnd.coerceAtLeast(0))
                val lineTop = layout.getLineTop(line)
                val lineBottom = layout.getLineBottom(line)
                (lineTop + lineBottom) / 2 - scroll.height / 2
            }
        )
        val panelBody = object : FrameLayout(this) {
            private val backGesture = RightSwipeBackGesture(this@OverlayService)
            override fun dispatchTouchEvent(event: MotionEvent): Boolean = backGesture.dispatch(
                event,
                canBegin = {
                    purpose == DictationPurpose.NOTE && exportPanel == null && !liveView.hasSelection() &&
                        event.y >= scroll.top && event.y < scroll.bottom &&
                        event.x >= scroll.left && event.x < scroll.right &&
                        panelResizeHandles.values.none { handle ->
                            handle.visibility == View.VISIBLE && event.x >= handle.left && event.x < handle.right &&
                                event.y >= handle.top && event.y < handle.bottom
                        }
                },
                dispatchToChildren = { super.dispatchTouchEvent(it) },
                goBack = ::archiveOrShowNotes,
            )
        }.apply {
            background = GradientDrawable().apply {
                cornerRadius = 24 * dp
                setColor(overlayPalette.surface)
                setStroke(dp.toInt().coerceAtLeast(1), overlayPalette.stroke)
            }
            clipToOutline = true
            elevation = 8 * dp
            addView(scroll, FrameLayout.LayoutParams(-1, -1).apply { topMargin = (48 * dp).toInt() })
        }
        val pointer = OverlayBubblePointerView(this).apply {
            setColors(overlayPalette.surface, overlayPalette.stroke)
            // The tail is drawn after the body and must remain on the same Z plane so its
            // short overlap hides the body's straight stroke without adding a rectangular
            // elevation shadow of its own.
            elevation = panelBody.elevation
            outlineProvider = null
        }
        val livePanel = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            elevation = 8 * dp
            addView(panelBody, FrameLayout.LayoutParams(livePanelW, livePanelH))
            // The decorative tail is above the body's border only at its short attachment area;
            // this lets the shared surface hide the otherwise straight seam without changing
            // the body's clipping for transcript content.
            addView(pointer, FrameLayout.LayoutParams(-1, -1))
        }
        livePanel.setOnApplyWindowInsetsListener { _, insets ->
            val nextInset = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            keyboardInset = nextInset
            // ADJUST_NOTHING overlays can receive 0 both before and after the
            // IME moves. Re-evaluate the absolute metrics/frame on every inset
            // dispatch; positionLivePanel only updates WindowManager when the
            // calculated geometry actually changed.
            repositionPanelIfVisibleScreenChanged()
            insets
        }
        livePanel.viewTreeObserver.addOnGlobalLayoutListener {
            repositionPanelIfVisibleScreenChanged()
        }
        val toolbar = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        var moveResetTriggered = false
        lateinit var moveResetRunnable: Runnable
        val moveHandle = TextView(this).apply {
            text = "⠿"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(overlayPalette.green)
            contentDescription = "Déplacer la fenêtre de texte. Appui long pour réinitialiser la taille et la position"
            isFocusable = true
            setOnLongClickListener {
                resetPanelPlacement()
                true
            }
            moveResetRunnable = Runnable {
                if (panelGestureStartRect != null) {
                    moveResetTriggered = true
                    performLongClick()
                }
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        moveResetTriggered = false
                        main.removeCallbacks(moveResetRunnable)
                        val accepted = beginPanelGesture(event.rawX, event.rawY, null)
                        if (accepted) main.postDelayed(moveResetRunnable, 550L)
                        accepted
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (moveResetTriggered) true else {
                            main.removeCallbacks(moveResetRunnable)
                            updatePanelGesture(event.rawX, event.rawY)
                        }
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        main.removeCallbacks(moveResetRunnable)
                        endPanelGesture(cancel = true)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        main.removeCallbacks(moveResetRunnable)
                        endPanelGesture(cancel = moveResetTriggered)
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        main.removeCallbacks(moveResetRunnable)
                        endPanelGesture(cancel = true)
                        true
                    }
                    else -> false
                }
            }
        }
        panelMoveHandle = moveHandle
        toolbar.addView(moveHandle, LinearLayout.LayoutParams((40 * dp).toInt(), (48 * dp).toInt()))
        panelTitle = TextView(this).apply {
            text = "Dictée"; textSize = 17f; setTextColor(overlayPalette.ink); gravity = Gravity.CENTER_VERTICAL
            runCatching { typeface = resources.getFont(R.font.caveat) }
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding((12 * dp).toInt(), 0, 0, 0)
        }
        toolbar.addView(panelTitle, LinearLayout.LayoutParams(0, -1, 1f))
        val stateMark = OverlayStateIndicatorView(this).apply {
            setVisualState(OverlayStateIndicatorView.VisualState.IDLE)
            contentDescription = "État de la dictée"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        stateIndicator = stateMark
        toolbar.addView(stateMark, LinearLayout.LayoutParams((40 * dp).toInt(), (48 * dp).toInt()))
        fun panelIcon(icon: Int, label: String, action: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(overlayPalette.ink)
            contentDescription = label
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(overlayWithAlpha(overlayPalette.green, 0x55)), null, null,
            )
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            setOnClickListener { action() }
        }
        val expand = panelIcon(R.drawable.ic_panel_expand, "Agrandir le panneau") {
            requestPanelTransition()
            panelExpanded = !panelExpanded
            currentAnchor?.let(::positionLivePanel)
        }
        panelExpandButton = expand
        val hide = panelIcon(R.drawable.ic_panel_hide, "Masquer le panneau sans arrêter la dictée") {
            panelHidden = true
            setLivePreviewVisible(false)
            toast("Glissez la pastille vers le haut pour revoir le texte.")
        }
        toolbar.addView(expand, LinearLayout.LayoutParams((48 * dp).toInt(), -1))
        toolbar.addView(hide, LinearLayout.LayoutParams((48 * dp).toInt(), -1))
        panelBody.addView(toolbar, FrameLayout.LayoutParams(-1, (48 * dp).toInt(), Gravity.TOP))
        // Floating ↓ button to return to tail and re-attach follow
        returnToTailButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_arrow_down)
            imageTintList = ColorStateList.valueOf(overlayPalette.green)
            contentDescription = "Revenir à la fin de la dictée"
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(overlayWithAlpha(overlayPalette.green, 0x55)), null, null,
            )
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            visibility = View.GONE
            setOnClickListener {
                editableTranscript.moveAnchorToEnd()
                liveText?.let { editor ->
                    editor.setSelection(editor.length())
                    editor.onCaretTargeted?.invoke(editor.length())
                }
                tailFollower?.let { follower ->
                    // Force immediate follow to tail
                    follower.changed()
                }
            }
        }
        panelBody.addView(returnToTailButton!!, FrameLayout.LayoutParams(
            (48 * dp).toInt(), (48 * dp).toInt(), Gravity.BOTTOM or Gravity.END
        ).apply { bottomMargin = (16 * dp).toInt(); rightMargin = (16 * dp).toInt() })
        val editorActions = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
        }
        fun editorAction(label: String, action: () -> Unit) = TextView(this).apply {
            text = label; textSize = 13f; gravity = Gravity.CENTER
            setTextColor(overlayPalette.green)
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(overlayWithAlpha(overlayPalette.green, 0x44)),
                GradientDrawable().apply { cornerRadius = 18 * dp; setColor(overlayPalette.raised) }, null)
            setOnClickListener { action() }
            editorActions.addView(this, LinearLayout.LayoutParams(0, (48 * dp).toInt(), 1f).apply {
                leftMargin = (3 * dp).toInt(); rightMargin = (3 * dp).toInt()
            })
        }
        noteBackButton = editorAction("‹ Retour", ::archiveOrShowNotes)
        noteInsertButton = editorAction("Insérer…", ::requestNoteInsertion)
        noteDoneButton = editorAction("Terminer", ::archiveOrShowNotes)
        editorActionsRow = editorActions
        panelBody.addView(editorActions, FrameLayout.LayoutParams(-1, (48 * dp).toInt()))

        val mediaRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        mediaToolbar = mediaRow
        listOf(
            Triple(R.drawable.ic_note_screenshot, "Capturer une série d’images de l’écran", { captureNoteImage(NoteImageKind.SCREENSHOT) }),
            Triple(R.drawable.ic_note_camera, "Prendre plusieurs photos ou scanner des documents", { captureNoteImage(NoteImageKind.CAMERA) }),
            Triple(R.drawable.ic_note_share, "Partager ou exporter la note avec ses images", { exportNoteWithImages(automatic = false) }),
        ).forEach { (icon, label, action) ->
            val button = panelIcon(icon, label, action)
            mediaButtons += button
            mediaRow.addView(button, LinearLayout.LayoutParams((48 * dp).toInt(), -1))
        }
        imageStrip = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val stripScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(imageStrip, android.view.ViewGroup.LayoutParams(-2, -1))
        }
        imageStripScroll = stripScroll
        mediaRow.addView(stripScroll, LinearLayout.LayoutParams(0, -1, 1f))
        panelBody.addView(mediaRow, FrameLayout.LayoutParams(-1, (48 * dp).toInt()))

        val vocabRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(overlayPalette.raised) }
            setPadding((12 * dp).toInt(), 0, 0, 0)
        }
        vocabularySuggestionText = TextView(this).apply {
            textSize = 12f
            setTextColor(overlayPalette.green)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setOnClickListener { saveVocabularySuggestion() }
        }
        vocabRow.addView(vocabularySuggestionText, LinearLayout.LayoutParams(0, -1, 1f))
        vocabRow.addView(TextView(this).apply {
            text = "×"; textSize = 22f; gravity = Gravity.CENTER
            setTextColor(overlayPalette.inkMuted)
            contentDescription = "Ignorer cette suggestion de vocabulaire"
            setOnClickListener { resetVocabularyLearning() }
        }, LinearLayout.LayoutParams((48 * dp).toInt(), -1))
        vocabularyBanner = vocabRow
        panelBody.addView(vocabRow, FrameLayout.LayoutParams(-1, (48 * dp).toInt()))

        fun resizeHandle(handle: PanelResizeHandle, glyph: String, label: String, gravity: Int) {
            val view = TextView(this).apply {
                text = glyph
                textSize = 18f
                this.gravity = Gravity.CENTER
                setTextColor(overlayPalette.green)
                contentDescription = label
                isFocusable = true
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> beginPanelGesture(event.rawX, event.rawY, handle)
                        MotionEvent.ACTION_MOVE -> updatePanelGesture(event.rawX, event.rawY)
                        MotionEvent.ACTION_POINTER_DOWN -> {
                            endPanelGesture(cancel = true)
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            endPanelGesture(cancel = false)
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            endPanelGesture(cancel = true)
                            true
                        }
                        else -> false
                    }
                }
            }
            panelResizeHandles[handle] = view
            panelBody.addView(view, FrameLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt(), gravity))
        }
        resizeHandle(PanelResizeHandle.TOP_LEFT, "⌜", "Redimensionner depuis le coin supérieur gauche", Gravity.TOP or Gravity.START)
        resizeHandle(PanelResizeHandle.TOP_RIGHT, "⌝", "Redimensionner depuis le coin supérieur droit", Gravity.TOP or Gravity.END)
        resizeHandle(PanelResizeHandle.BOTTOM_RIGHT, "⌟", "Redimensionner depuis le coin inférieur droit", Gravity.BOTTOM or Gravity.END)
        resizeHandle(PanelResizeHandle.BOTTOM_LEFT, "⌞", "Redimensionner depuis le coin inférieur gauche", Gravity.BOTTOM or Gravity.START)

        // La fenêtre interactive ne contient que la pastille et garde sa taille fixe.
        val lp = WindowManager.LayoutParams(
            pillW, pillH, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        }
        val initialAnchor = prefs.loadAnchor(pillW, pillH, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val initialPosition = OverlayPlacement.pillPosition(initialAnchor, Rect(0, 0, pillW, pillH), screenRect())
        lp.x = initialPosition.x
        lp.y = initialPosition.y
        val panelParams = WindowManager.LayoutParams(
            livePanelW, livePanelH, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            // IME insets are handled by positionLivePanel; do not resize the window twice.
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }

        var downX = 0; var downY = 0; var touchX = 0f; var touchY = 0f; var moved = false
        var dragLastRawX = 0f; var dragLastRawY = 0f
        var touchInterrupted = false
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val gestureMode = PillGestureMode(touchSlop)
        val formatGesture = VerticalSwipeGesture(
            touchSlop, maxOf(36 * dp, 3 * touchSlop),
            direction = VerticalSwipeGesture.Direction.UP,
        )
        val textGesture = VerticalSwipeGesture(
            touchSlop, maxOf(44 * dp, 3 * touchSlop),
            direction = VerticalSwipeGesture.Direction.UP,
        )
        val pauseGesture = VerticalSwipeGesture(
            touchSlop, maxOf(56 * dp, 3 * touchSlop),
            direction = VerticalSwipeGesture.Direction.DOWN,
        )
        val notesGesture = HorizontalSwipeGesture(
            touchSlop, maxOf(36 * dp, 3 * touchSlop),
            HorizontalSwipeGesture.Direction.LEFT,
        )
        var gestureReady = false
        fun hideGestureHint() {
            gestureHint.visibility = View.GONE
            gestureReady = false
        }
        fun previewGesture(dx: Float, dy: Float) {
            val format = formatGesture.progress(dx, dy)
            val up = textGesture.progress(dx, dy)
            val down = pauseGesture.progress(dx, dy)
            val left = notesGesture.progress(dx, dy)
            val progress = maxOf(format, up, down, left)
            gestureHint.visibility = if (progress > 0f) View.VISIBLE else View.GONE
            gestureHint.text = when {
                format > 0f -> "↑ Format"
                left > 0f -> if (activeRun != null || recoveredDraft != null) "← Archiver" else "← Notes"
                up > 0f -> when {
                    purpose == DictationPurpose.NOTE -> "↑ Note"
                    panelHidden && isTranscriptEditable() -> "↑ Texte"
                    state == State.PAUSED || state == State.PAUSING -> "↑ Insérer"
                    isTranscriptEditable() -> "↑ Texte"
                    else -> ""
                }
                down > 0f -> "↓ Pause"
                else -> ""
            }
            gestureHint.alpha = 0.35f + 0.65f * progress
            val ready = progress >= 1f
            if (ready && !gestureReady) pillView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            gestureReady = ready
        }
        val longPress = Runnable {
            if (!touchInterrupted && gestureMode.hold()) {
                formatGesture.cancel()
                textGesture.cancel()
                pauseGesture.cancel()
                notesGesture.cancel()
                tapCoordinator.reset()
                gestureHint.text = "↕ Déplacer"
                gestureHint.alpha = 1f
                gestureHint.visibility = View.VISIBLE
                vibrate(35)
            }
        }

        fun reducedPanelObstacle(): Rect? = if (
            livePreviewVisible && !panelExpanded && customPanelPlacement && exportPanel == null
        ) panelBodyFromCurrentLayout() else null

        fun accessiblePillDrop(current: Rect, screen: Rect): Pair<Anchor, Rect>? {
            val obstacle = reducedPanelObstacle() ?: run {
                val anchor = OverlayPlacement.snap(Point(current.x, current.y), Rect(0, 0, current.width, current.height), screen)
                val point = OverlayPlacement.pillPosition(anchor, Rect(0, 0, current.width, current.height), screen)
                return anchor to Rect(point.x, point.y, current.width, current.height)
            }
            val pillSize = Rect(0, 0, current.width, current.height)
            val verticalOffset = if (screen.height <= current.height) 0f
            else ((current.y - screen.y).toFloat() / (screen.height - current.height)).coerceIn(0f, 1f)
            val horizontalOffset = if (screen.width <= current.width) 0f
            else ((current.x - screen.x).toFloat() / (screen.width - current.width)).coerceIn(0f, 1f)
            data class Drop(val anchor: Anchor, val rect: Rect, val distance: Int)
            val geometry = panelGeometry()
            val candidates = listOf(
                Anchor(Edge.LEFT, verticalOffset),
                Anchor(Edge.TOP, horizontalOffset),
                Anchor(Edge.RIGHT, verticalOffset),
                Anchor(Edge.BOTTOM, horizontalOffset),
            ).mapNotNull { anchor ->
                val point = OverlayPlacement.pillPosition(anchor, pillSize, screen)
                val target = Rect(point.x, point.y, current.width, current.height)
                val reached = geometry.move(
                    current,
                    (target.x - current.x).toFloat(),
                    (target.y - current.y).toFloat(),
                    screen,
                    obstacle,
                )
                target.takeIf { reached == it }?.let {
                    Drop(anchor, it, abs(it.x - current.x) + abs(it.y - current.y))
                }
            }
            return candidates.minWithOrNull(compareBy<Drop> { it.distance })?.let { it.anchor to it.rect }
        }

        fun finishDrag() {
            val screen = screenRect()
            val pillSize = Rect(0, 0, lp.width, lp.height)
            val current = Rect(lp.x, lp.y, lp.width, lp.height)
            val drop = accessiblePillDrop(current, screen)
            pillPositionBeforeKeyboard = null
            if (drop != null) {
                val (finalAnchor, final) = drop
                currentAnchor = finalAnchor
                lp.x = final.x
                lp.y = final.y
                prefs.saveAnchor(finalAnchor)
            }
            updatePillLayout()
            prefs.buttonX = lp.x
            prefs.buttonY = lp.y
        }

        fun updateDrag(rawX: Float, rawY: Float) {
            val stepDx = rawX - dragLastRawX
            val stepDy = rawY - dragLastRawY
            val totalDx = rawX - touchX
            val totalDy = rawY - touchY
            dragLastRawX = rawX
            dragLastRawY = rawY
            if (!moved && abs(totalDx) + abs(totalDy) <= touchSlop) return
            moved = true
            tapCoordinator.reset()
            main.removeCallbacks(longPress)
            val screen = screenRect()
            val pillSize = Rect(0, 0, lp.width, lp.height)
            val current = Rect(lp.x, lp.y, lp.width, lp.height)
            val panelObstacle = reducedPanelObstacle()
            val next = if (panelObstacle != null) {
                panelGeometry().move(current, stepDx, stepDy, screen, panelObstacle)
            } else {
                val clamped = OverlayPlacement.clampPill(
                    Point((downX + totalDx).toInt(), (downY + totalDy).toInt()),
                    pillSize,
                    screen,
                )
                Rect(clamped.x, clamped.y, lp.width, lp.height)
            }
            lp.x = next.x
            lp.y = next.y
            val dragAnchor = OverlayPlacement.snap(
                Point(lp.x, lp.y), pillSize, screen,
            )
            // The pointer follows the live window coordinates and the provisional edge while a
            // drag is in progress; waiting for ACTION_UP would leave it attached to the old side.
            currentAnchor = dragAnchor
            updatePillLayout(dragAnchor)
        }

        pillView.setOnTouchListener { _, ev ->
            if (exportPanel != null) return@setOnTouchListener true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dismissFloatingMenu()
                    hideGestureHint()
                    downX = lp.x; downY = lp.y; touchX = ev.rawX; touchY = ev.rawY
                    dragLastRawX = ev.rawX; dragLastRawY = ev.rawY
                    moved = false; touchInterrupted = false
                    gestureMode.begin()
                    val canSelectFormat = (state == State.IDLE || state == State.MIC_UNARMED) &&
                        activeRun == null && recoveredDraft == null &&
                        !hasImageCaptureInFlight() && !imageDeliveryBusy
                    formatGesture.begin(canSelectFormat)
                    notesGesture.begin(state == State.IDLE || state == State.MIC_UNARMED || isTranscriptEditable())
                    textGesture.begin(isTranscriptEditable())
                    pauseGesture.begin(state == State.RECORDING)
                    wake()
                    main.removeCallbacks(longPress)
                    main.postDelayed(longPress, 400)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    touchInterrupted = true
                    main.removeCallbacks(longPress)
                    hideGestureHint()
                    formatGesture.cancel()
                    textGesture.cancel()
                    pauseGesture.cancel()
                    notesGesture.cancel()
                    tapCoordinator.reset()
                    if (gestureMode.mode == PillGestureMode.Mode.DRAG && moved) finishDrag()
                    gestureMode.cancel()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (touchInterrupted) return@setOnTouchListener true
                    val dx = ev.rawX - touchX; val dy = ev.rawY - touchY
                    gestureMode.move(dx, dy)
                    if (gestureMode.mode == PillGestureMode.Mode.DRAG) {
                        updateDrag(ev.rawX, ev.rawY)
                    } else if (gestureMode.mode == PillGestureMode.Mode.SHORTCUT) {
                        main.removeCallbacks(longPress)
                        tapCoordinator.reset()
                        previewGesture(dx, dy)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    hideGestureHint()
                    if (touchInterrupted) return@setOnTouchListener true
                    val dx = ev.rawX - touchX; val dy = ev.rawY - touchY
                    gestureMode.move(dx, dy)
                    if (gestureMode.mode == PillGestureMode.Mode.DRAG) {
                        updateDrag(ev.rawX, ev.rawY)
                        if (moved) finishDrag()
                    } else if (gestureMode.mode == PillGestureMode.Mode.SHORTCUT) {
                        tapCoordinator.reset()
                        val selectFormat = formatGesture.release(dx, dy)
                        val showText = textGesture.release(dx, dy)
                        val pauseRecording = pauseGesture.release(dx, dy)
                        val selectNotes = notesGesture.release(dx, dy)
                        if (selectFormat) {
                            vibrate(15)
                            showQuickFormatMenu()
                        } else if (pauseRecording && state == State.RECORDING) {
                            vibrate(15)
                            pauseRec()
                        } else if (selectNotes) {
                            vibrate(15)
                            archiveOrShowNotes()
                        } else if (showText && (state == State.PAUSED || state == State.PAUSING)) {
                            vibrate(15)
                            val run = activeRun
                            if (purpose == DictationPurpose.NOTE || panelHidden) {
                                panelHidden = false
                                setLivePreviewVisible(true)
                            } else if (run != null) {
                                run.resumeAfterPause = false
                                run.finishAfterPause = true
                                if (state == State.PAUSED) stopRec()
                            } else insertPausedMessage()
                        } else if (showText && isTranscriptEditable()) {
                            vibrate(15)
                            panelHidden = false
                            setLivePreviewVisible(true)
                        }
                    } else {
                        val now = SystemClock.uptimeMillis()
                        val surfaceState = when (state) {
                            State.IDLE -> DictationTapGestureCoordinator.SurfaceState.IDLE
                            State.RECORDING -> DictationTapGestureCoordinator.SurfaceState.RECORDING
                            State.TRANSCRIBING -> DictationTapGestureCoordinator.SurfaceState.TRANSCRIBING
                            State.PAUSED, State.PAUSING -> DictationTapGestureCoordinator.SurfaceState.PAUSED
                            State.CANCELLING -> DictationTapGestureCoordinator.SurfaceState.CANCELLING
                            State.MIC_UNARMED -> DictationTapGestureCoordinator.SurfaceState.MIC_UNARMED
                        }
                        handleTapDecision(tapCoordinator.onTap(surfaceState, now), now)
                    }
                    formatGesture.cancel()
                    textGesture.cancel()
                    pauseGesture.cancel()
                    notesGesture.cancel()
                    gestureMode.cancel()
                    true
                }
                else -> false
            }
        }
        pillView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                main.removeCallbacks(longPress)
                gestureMode.cancel()
            }
        })
        if (!overlaySuppressed) {
            try {
                wm.addView(pillView, lp)
                pillAttached = true
            } catch (e: Exception) {
                Log.e(TAG, "addView echec: ${e.javaClass.simpleName}")
                return
            }
        }
        container = pillView; pill = pillView; wave = waveView; loader = loaderView
        liveText = liveView
        // Wire up onCaretTargeted to update return-to-tail button visibility
        liveText?.onCaretTargeted = { offset ->
            updateReturnToTailButtonVisibility()
        }
        liveScroll = scroll
        this.livePanel = livePanel
        livePanelBody = panelBody
        bubblePointer = pointer
        bubblePointerLength = (12 * dp).toInt().coerceAtLeast(1)
        params = lp
        liveParams = panelParams
        currentAnchor = initialAnchor
        customPanelPlacement = panelPrefs.load() != null
        // Prepare the hidden editor window before the first microphone tap.
        if (!overlaySuppressed) {
            try {
                wm.addView(livePanel, panelParams)
                livePanelAdded = true
                positionLivePanel(initialAnchor)
            } catch (e: Exception) {
                Log.w(TAG, "event=panel_prepare outcome=deferred type=${e.javaClass.simpleName}")
            }
        }
        if (pillAttached) {
            pillView.post { waveView.settle() } // dessine l'onde calme au repos
            scheduleCollapse()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val nextNightMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val themeChanged = nextNightMode != Configuration.UI_MODE_NIGHT_UNDEFINED && nextNightMode != lastNightMode
        lastNightMode = nextNightMode
        super.onConfigurationChanged(newConfig)
        // A night-mode transition should keep an open notes menu and the active
        // transcript intact. Other configuration changes still dismiss transient menus before
        // their old geometry is used again.
        if (!themeChanged) dismissFloatingMenu()
        cancelPanelTransition()
        // A saved temporary keyboard lift belongs to the old display geometry. Rebuild from the
        // normalized anchor after rotation/density changes instead of restoring stale pixels.
        pillPositionBeforeKeyboard = null
        val lp = params ?: return
        val dp = resources.displayMetrics.density
        baseButtonW = (74 * dp).toInt()
        baseButtonH = (44 * dp).toInt()
        lp.width = baseButtonW
        lp.height = baseButtonH
        val panelParams = liveParams
        val text = liveText
        lastPanelScreen = null
        if (panelParams != null && text != null) {
            val safeScreen = screenRect()
            livePanelW = min((312 * dp).toInt(), (safeScreen.width - (16 * dp).toInt()).coerceAtLeast(1))
            livePanelH = text.lineHeight * 3 + (20 * dp).toInt()
            panelParams.width = livePanelW
            panelParams.height = livePanelH
        }
        val anchor = currentAnchor ?: prefs.loadAnchor(baseButtonW, baseButtonH, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        currentAnchor = anchor
        val point = OverlayPlacement.pillPosition(anchor, Rect(0, 0, lp.width, lp.height), screenRect())
        lp.x = point.x
        lp.y = point.y
        updatePillLayout()
        if (themeChanged) refreshOverlayTheme()
    }

    /** Canonical projection source for draft recovery when the editor view is not yet attached. */
    private fun storedTranscriptProjection(textOverride: String? = null): TranscriptImageProjection {
        val supplied = textOverride ?: draftStore.load().orEmpty()
        val note = activeNoteId?.let(notes::get)
        val legacy = if (note != null)
            TranscriptImageBlocks.fromLegacyNoteDraft(supplied, note.images)
        else null
        val raw = TranscriptImageBlocks.rawText(legacy?.rawText() ?: supplied)
        val base = if (note != null) {
            val saved = legacy ?: TranscriptImageBlocks.fromNote(note.text, note.images)
            val mapped = if (saved.rawText() == raw) saved else {
                val offsets = mutableMapOf<Int, Int>()
                val shifted = saved.blocks.map { block ->
                    val anchor = DraftImageContext.move(
                        listOf(DraftImageCapture(block.id, block.rawOffset)),
                        saved.rawText(),
                        raw,
                    ).single().offset
                    val order = offsets.getOrDefault(anchor, 0)
                    offsets[anchor] = order + 1
                    block.copy(rawOffset = anchor, orderAtOffset = order)
                }
                TranscriptImageBlocks.fromBlocks(raw, shifted)
            }
            mapped
        } else TranscriptImageBlocks.fromBlocks(raw, emptyList())
        return TranscriptImageBlocks.combine(base, draftStore.captures())
    }

    private fun currentTranscriptProjection(): TranscriptImageProjection =
        liveText?.let(imageBlockRenderer::read) ?: storedTranscriptProjection()

    private fun projectionForText(text: String): TranscriptImageProjection {
        val raw = TranscriptImageBlocks.rawText(text)
        val current = liveText?.let(imageBlockRenderer::read)
        if (current != null && current.rawText() == raw) return current
        val stored = storedTranscriptProjection()
        val source = current ?: stored
        val before = current?.rawText() ?: draftStore.load().orEmpty()
        val shifted = source.blocks.map { block ->
            val anchor = DraftImageContext.move(
                listOf(DraftImageCapture(block.id, block.rawOffset)),
                before,
                raw,
            ).single().offset
            block.copy(rawOffset = anchor)
        }
        return TranscriptImageBlocks.combine(TranscriptImageBlocks.fromBlocks(raw, shifted), draftStore.captures())
    }

    private fun renderTranscriptProjection(
        projection: TranscriptImageProjection,
        selectionStartRaw: Int? = null,
        selectionEndRaw: Int? = selectionStartRaw,
        caret: TranscriptImageCaret? = null,
    ) {
        val editor = liveText ?: return
        val start = caret?.let(projection::editorOffsetForCaret)
            ?: selectionStartRaw?.let(projection::editorOffsetForRaw)
        val end = caret?.let(projection::editorOffsetForCaret)
            ?: selectionEndRaw?.let(projection::editorOffsetForRaw)
        updatingLiveText = true
        try { imageBlockRenderer.render(editor, projection, start, end) }
        finally { updatingLiveText = false }
    }

    private fun rawTranscriptText(): String =
        liveText?.let { imageBlockRenderer.read(it).rawText() } ?: TranscriptImageBlocks.rawText(draftStore.load().orEmpty())

    private fun noteImagesIn(projection: TranscriptImageProjection): List<NoteImage> =
        projection.blocks.flatMap { it.images }.distinctBy { it.id }

    private fun captureNoteImage(kind: NoteImageKind) {
        if (!isTranscriptEditable() || hasImageCaptureInFlight() || imageDeliveryBusy) return
        if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
            toast("Déverrouillez le téléphone pour capturer une image.")
            return
        }
        if (kind == NoteImageKind.SCREENSHOT && WhisperAccessibilityService.connected == null) {
            toast("Activez le service d’accessibilité DictAI pour capturer l’écran.")
            return
        }
        val projection = currentTranscriptProjection()
        val rawText = projection.rawText()
        asyncDraftPersister.flushNow(rawText)
        val visibleImages = projection.blocks.flatMap { it.images }.distinctBy { it.id }
        val remaining = (NoteImage.MAX_IMAGES - visibleImages.size).coerceAtLeast(0)
        if (remaining == 0) { toast("La note est limitée à ${NoteImage.MAX_IMAGES} images."); return }
        val editor = liveText
        val selection = editor?.selectionEnd?.takeIf { it >= 0 } ?: (editor?.length() ?: 0)
        val caret = projection.caretForEditor(selection)
        val pending = runCatching { imageStore.beginBatch(
            kind,
            resume = state == State.RECORDING,
            number = NoteImage.nextNumber(visibleImages, rawText),
            maxImages = remaining,
        ) }.getOrElse {
            toast("Capture indisponible : vérifiez l’espace de stockage."); return
        }
        val existingNoteImages = notes.get(activeNoteId)?.images?.size ?: 0
        if (!draftStore.reserveCapture(pending.id, existingNoteImages, caret.rawOffset, caret.orderAtOffset)) {
            runCatching { imageStore.cancelBatch(pending.id) }
            if (!clearPendingSafely(pending.id)) {
                toast("La session de capture reste récupérable; réessayez après redémarrage du service.")
                return
            }
            toast("La note est limitée à ${NoteImage.MAX_IMAGES} images.")
            return
        }
        screenshotBatchId = if (kind == NoteImageKind.SCREENSHOT) pending.id else null
        refreshNoteImages()
        releaseTranscriptFocus()
        dismissFloatingMenu()
        formatDialog?.dismiss()
        if (kind == NoteImageKind.CAMERA) {
            if (state == State.RECORDING) pauseRec()
            launchCameraWhenPaused(pending)
        } else {
            if (state == State.RECORDING) pauseRec()
            showScreenshotBatchWhenPaused(pending)
        }
    }

    private fun showScreenshotBatchWhenPaused(pending: PendingNoteCapture) {
        if (localEngineLifecycle.isDestroyed() || imageStore.pending()?.id != pending.id) return
        if (state == State.PAUSING) { main.postDelayed({ showScreenshotBatchWhenPaused(pending) }, 60); return }
        if (state != State.PAUSED) {
            imageStore.fail(pending.id, "Capture interrompue : texte conservé.")
            cancelScreenshotBatch(pending.id, showMessage = true)
            return
        }
        captureWindowsHidden = true
        container?.visibility = View.GONE
        setLivePreviewVisible(false)
        showScreenshotBatchBar(pending)
    }

    private fun showScreenshotBatchBar(pending: PendingNoteCapture) {
        if (localEngineLifecycle.isDestroyed() || overlaySuppressed || pending.id != screenshotBatchId) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val bar = screenshotBatchBar ?: ScreenshotBatchBar(this).also { screenshotBatchBar = it }
        bar.bind(pending)
        if (pending.accepted) {
            bar.showDeliveryRetry()
            bar.onCapture = { retryAcceptedBatchDelivery(pending) }
            bar.onAccept = null
            bar.onCancel = null
            bar.onRemoveImage = null
        } else {
            bar.onCapture = { captureScreenshotInBatch(pending.id) }
            bar.onAccept = { acceptScreenshotBatch(pending.id) }
            bar.onCancel = { cancelScreenshotBatch(pending.id) }
            bar.onRemoveImage = { imageId ->
                runCatching { imageStore.removeBatchImage(pending.id, imageId) }
                imageStore.pending()?.takeIf { it.id == pending.id }?.let(::showScreenshotBatchBar)
            }
        }
        val bounds = screenRect()
        val lp = screenshotBatchParams ?: WindowManager.LayoutParams(
            min((360 * resources.displayMetrics.density).toInt(), (bounds.width - 16).coerceAtLeast(1)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (24 * resources.displayMetrics.density).toInt()
            windowAnimations = 0
        }.also { screenshotBatchParams = it }
        if (!screenshotBatchBarAdded) runCatching { wm.addView(bar, lp); screenshotBatchBarAdded = true }
        else runCatching { wm.updateViewLayout(bar, lp) }
    }

    private fun hideScreenshotBatchBar() {
        val bar = screenshotBatchBar ?: return
        if (!screenshotBatchBarAdded) return
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(bar) }
        screenshotBatchBarAdded = false
    }

    private fun clearPendingSafely(sessionId: String): Boolean = runCatching {
        imageStore.clearPending(sessionId)
        true
    }.onFailure { error ->
        Log.w(TAG, "event=image_batch_clear outcome=retry type=${error.javaClass.simpleName}")
    }.getOrDefault(false)

    private fun hasImageCaptureInFlight(): Boolean = imageStore.pending() != null || acceptedBatchRetry != null

    private fun captureScreenshotInBatch(sessionId: String) {
        if (screenshotCaptureBusy) return
        val pending = imageStore.retryBatch(sessionId)?.takeIf { it.id == sessionId && !it.accepted } ?: return
        if (pending.allImages.size >= pending.maxImages) { showScreenshotBatchBar(pending); return }
        val accessibility = WhisperAccessibilityService.connected
        if (accessibility == null) { toast("Service de capture indisponible."); return }
        screenshotCaptureBusy = true
        hideScreenshotBatchBar()
        container?.visibility = View.GONE
        setLivePreviewVisible(false)
        main.postDelayed({
            if (imageStore.pending()?.let { it.id == sessionId && !it.accepted } != true || localEngineLifecycle.isDestroyed()) {
                screenshotCaptureBusy = false
                return@postDelayed
            }
            val currentAccessibility = WhisperAccessibilityService.connected
            if (currentAccessibility == null) {
                imageStore.fail(sessionId, "Service de capture indisponible. Réessayez.")
                screenshotCaptureBusy = false
                imageStore.pending()?.let(::showScreenshotBatchBar)
            } else NoteScreenshot.capture(currentAccessibility, imageStore, sessionId,
                restoreWindows = {
                    main.post {
                        screenshotCaptureBusy = false
                        imageStore.pending()?.takeIf { it.id == sessionId && !it.accepted }?.let(::showScreenshotBatchBar)
                    }
                },
                finished = {
                    screenshotCaptureBusy = false
                    if (imageStore.pending()?.id == sessionId) imageStore.pending()?.let(::showScreenshotBatchBar)
                })
        }, 250)
    }

    private fun acceptScreenshotBatch(sessionId: String) {
        if (screenshotBatchId != sessionId || screenshotCaptureBusy) return
        val pending = imageStore.pending()?.takeIf { it.id == sessionId && it.batch } ?: return
        if (pending.allImages.isEmpty()) { toast("Prenez au moins une capture avant de valider."); return }
        runCatching { imageStore.acceptBatch(sessionId) }
            .onFailure { toast(it.message ?: "Impossible de valider cette série."); return }
        hideScreenshotBatchBar()
        finishPendingImage()
    }

    private fun cancelScreenshotBatch(sessionId: String, showMessage: Boolean = false) {
        if (screenshotBatchId != sessionId) return
        val pending = imageStore.pending()?.takeIf { it.id == sessionId } ?: return
        if (pending.accepted) return
        if (runCatching { imageStore.cancelBatch(sessionId) }.isFailure) {
            restoreAfterImageBatch(null)
            val retry = imageStore.pending()?.takeIf { it.id == sessionId }
            screenshotBatchId = retry?.id
            retry?.let(::showScreenshotBatchBar)
            toast("Impossible de terminer l’annulation. La série reste récupérable.")
            return
        }
        if (!clearPendingSafely(sessionId)) {
            restoreAfterImageBatch(null)
            val retry = imageStore.pending()?.takeIf { it.id == sessionId }
            screenshotBatchId = retry?.id
            retry?.let(::showScreenshotBatchBar)
            toast("Annulation enregistrée; réessayez pour terminer le nettoyage de la série.")
            return
        }
        draftStore.forgetCaptures(setOf(sessionId))
        hideScreenshotBatchBar()
        screenshotBatchId = null
        restoreAfterImageBatch(null)
        refreshNoteImages()
        if (pending.resumeListening && activeRun != null && state == State.PAUSED && !archiveAfterImageDelivery)
            resumeRec()
        if (showMessage) toast("Capture annulée. Le texte est conservé.")
    }

    private fun restoreAfterImageBatch(caret: TranscriptImageCaret?) {
        captureWindowsHidden = false
        container?.visibility = View.VISIBLE
        val projection = storedTranscriptProjection()
        renderTranscriptProjection(projection, caret = caret)
        persistDraft(projection.rawText())
        setLivePreviewVisible(isTranscriptEditable())
        screenshotBatchId = null
        refreshNoteImages()
    }

    private fun launchCameraWhenPaused(pending: PendingNoteCapture) {
        if (localEngineLifecycle.isDestroyed() || imageStore.pending()?.id != pending.id) return
        if (state == State.PAUSING) { main.postDelayed({ launchCameraWhenPaused(pending) }, 60); return }
        if (state != State.PAUSED) {
            imageStore.fail(pending.id, "Photo interrompue : note conservée.")
            finishPendingImage()
            return
        }
        try {
            captureWindowsHidden = true
            // The in-app viewfinder owns camera access while visible; keep the pill available.
            container?.visibility = View.VISIBLE
            setLivePreviewVisible(false)
            startActivity(Intent(this, NoteCameraActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("captureId", pending.id))
        } catch (_: Exception) {
            restoreCaptureWindows()
            imageStore.fail(pending.id, "Impossible d’ouvrir l’appareil photo.")
            finishPendingImage()
        }
    }

    private fun restoreCaptureWindows() {
        if (localEngineLifecycle.isDestroyed()) return
        captureWindowsHidden = false
        container?.visibility = View.VISIBLE
        setLivePreviewVisible(isTranscriptEditable())
    }

    private fun recoverPendingImage() {
        val pending = imageStore.pending() ?: return
        if (pending.batch) {
            if (pending.accepted) { finishPendingImage(); return }
            if (pending.error != null) { finishPendingImage(); return }
            if (pending.kind == NoteImageKind.SCREENSHOT) {
                screenshotBatchId = pending.id
                if (state != State.PAUSED) setState(State.PAUSED)
                showScreenshotBatchWhenPaused(pending)
            } else if (!NoteCameraActivity.handles(pending.id)) {
                if (state != State.PAUSED) setState(State.PAUSED)
                launchCameraWhenPaused(pending)
            }
            return
        }
        if (!pending.complete && pending.kind == NoteImageKind.SCREENSHOT)
            imageStore.fail(pending.id, "Capture interrompue : texte conservé.")
        if (!pending.complete && pending.kind == NoteImageKind.CAMERA && !NoteCameraActivity.handles(pending.id))
            imageStore.fail(pending.id, "Photo interrompue : texte conservé.")
        // A surviving in-app viewfinder may still finish its pending capture after service recovery.
        finishPendingImage()
    }

    private fun finishPendingImage() {
        if (localEngineLifecycle.isDestroyed() || imageDeliveryBusy) return
        val pending = imageStore.pending()?.takeIf { it.complete } ?: return
        if (pending.batch) {
            if (!pending.accepted) {
                // An explicit cancel/failure has no accepted media. Remove only its reservation.
                if (!clearPendingSafely(pending.id)) {
                    restoreAfterImageBatch(null)
                    val retry = imageStore.pending()?.takeIf { it.id == pending.id }
                    screenshotBatchId = retry?.id
                    retry?.let(::showScreenshotBatchBar)
                    toast("Le nettoyage de la capture a échoué. La session reste récupérable.")
                    return
                }
                draftStore.forgetCaptures(setOf(pending.id))
                hideScreenshotBatchBar()
                screenshotBatchId = null
                restoreAfterImageBatch(null)
                pending.error?.let(::toast)
                if (pending.resumeListening && activeRun != null && state == State.PAUSED && !archiveAfterImageDelivery)
                    resumeRec()
                finishImageDelivery()
                return
            }
            deliverAcceptedBatch(pending)
            return
        }
        restoreCaptureWindows()
        // Complete an old in-flight contextual capture after an update without losing its image.
        if (!pending.clipboardOnly) {
            val note = notes.get(pending.noteId)
            if (note == null) imageStore.delete(pending.id)
            else if (pending.image != null && note.images.none { it.id == pending.id } && note.images.size < NoteImage.MAX_IMAGES)
                notes.save(note.id, note.text, note.images + pending.image)
            else if (pending.image == null) {
                val text = NoteImageMarkers.remove(note.text, pending.number)
                notes.save(note.id, text)
                if (activeNoteId == note.id) replaceNoteText(text)
            }
        }
        if (!clearPendingSafely(pending.id))
            toast("La capture est conservée; le nettoyage sera réessayé au prochain démarrage.")
        refreshNoteImages()
        if (pending.image != null) {
            draftStore.completeCapture(pending.image)
            if (activeNoteId != null && pending.clipboardOnly) {
                val saved = saveNoteWithCaptures(rawTranscriptText())
                replaceNoteText(saved.text)
            }
            val retained = draftStore.captures().any { it.id == pending.id } ||
                notes.get(activeNoteId)?.images?.any { it.id == pending.id } == true || !pending.clipboardOnly
            copyCapturedImage(pending.image, discardSource = !retained, saveInGallery = true)
        } else {
            draftStore.removeCapture(pending.id)
            pending.error?.let(::toast)
        }
        if (activeRun?.finishAfterCapture == true && state == State.PAUSED) stopRec()
        else if (pending.kind == NoteImageKind.CAMERA && pending.resumeListening && !archiveAfterImageDelivery && activeRun != null && state == State.PAUSED)
            resumeRec()
        if (pending.image == null) finishImageDelivery()
    }

    private fun retryAcceptedBatchDelivery(fallback: PendingNoteCapture) {
        if (imageDeliveryBusy || localEngineLifecycle.isDestroyed()) return
        val pending = imageStore.pending()?.takeIf { it.id == fallback.id && it.accepted }
            ?: acceptedBatchRetry?.takeIf { it.id == fallback.id }
            ?: fallback
        if (pending.accepted) deliverAcceptedBatch(pending)
    }

    private fun deliverAcceptedBatch(pending: PendingNoteCapture) {
        val captures = draftStore.captures()
        val anchor = captures.firstOrNull { it.id == pending.id }
            ?: captures.firstOrNull { it.groupId == pending.id }
        val anchorAfter = anchor?.let { TranscriptImageCaret(it.offset, it.orderAtOffset + 1) }
        val existingNoteImages = notes.get(activeNoteId)?.images?.size ?: 0
        val committed = runCatching {
            draftStore.completeBatch(pending.id, pending.allImages, existingNoteImages)
        }.getOrDefault(false)
        if (!committed) {
            acceptedBatchRetry = pending
            restoreAfterImageBatch(anchorAfter)
            screenshotBatchId = pending.id
            showScreenshotBatchBar(pending)
            toast("La série n’a pas pu être enregistrée durablement. Réessayez l’ajout au texte.")
            return
        }
        // Keep the accepted session until the full image batch is durable in the draft.
        if (!clearPendingSafely(pending.id)) {
            acceptedBatchRetry = pending
            restoreAfterImageBatch(anchorAfter)
            screenshotBatchId = pending.id
            val retry = imageStore.pending()?.takeIf { it.id == pending.id && it.accepted } ?: pending
            showScreenshotBatchBar(retry)
            toast("Images conservées dans le brouillon. Réessayez l’ajout des images pour terminer.")
            return
        }
        acceptedBatchRetry = null
        hideScreenshotBatchBar()
        screenshotBatchId = null
        restoreAfterImageBatch(anchorAfter)
        val count = pending.allImages.size
        toast(if (count == 1) "1 image ajoutée au texte." else "$count images ajoutées au texte.")
        saveAcceptedBatchToGallery(pending)
    }

    private fun acceptedBatchImageIds(): Set<String> = buildSet {
        imageStore.pending()?.takeIf { it.batch && it.accepted }?.allImages?.forEach { add(it.id) }
        acceptedBatchRetry?.allImages?.forEach { add(it.id) }
    }

    private fun saveAcceptedBatchToGallery(pending: PendingNoteCapture) {
        imageDeliveryBusy = true
        refreshNoteImages()
        thread(name = "dictai-batch-gallery") {
            val failed = pending.allImages.filter { image ->
                runCatching { CapturedImageGallery.save(this, image) }.isFailure
            }
            main.post {
                if (localEngineLifecycle.isDestroyed()) return@post
                if (failed.isNotEmpty() && purpose == DictationPurpose.MESSAGE) {
                    val originalPurpose = purpose
                    val note = saveNoteWithCaptures(rawTranscriptText())
                    purpose = originalPurpose
                    draftStore.purpose = originalPurpose
                    draftStore.noteId = note.id
                    toast("Une partie des images n’a pas pu être copiée dans Photos. La série reste conservée dans la note « " + note.title + " ».")
                } else if (failed.isNotEmpty()) {
                    toast("Certaines images n’ont pas pu être copiées dans Photos; elles restent dans la note.")
                }
                if (activeRun?.finishAfterCapture == true && state == State.PAUSED) stopRec()
                else if (pending.resumeListening && activeRun != null && state == State.PAUSED && !archiveAfterImageDelivery)
                    resumeRec()
                finishImageDelivery()
            }
        }
    }

    private fun copyCapturedImage(image: NoteImage, discardSource: Boolean = false, saveInGallery: Boolean = false) {
        imageDeliveryBusy = true
        refreshNoteImages()
        thread(name = "dictai-image-clipboard") {
            // Copy the already resized JPEG bytes: no numbering, second encoding or LLM.
            val gallery = if (saveInGallery) runCatching { CapturedImageGallery.save(this, image) } else null
            val prepared = gallery?.getOrNull()?.let { Result.success(it) }
                ?: runCatching { NoteImagePaste.prepare(this, image) }
            if (discardSource && prepared.isSuccess) imageStore.delete(image.id)
            main.post {
                if (localEngineLifecycle.isDestroyed()) return@post
                val copied = prepared.getOrNull()?.let { NoteImagePaste.copy(this, it) } == true
                if (copied) preserveImageClipboard = true
                val saved = gallery?.isSuccess == true
                NoteImagePaste.recordCopy(this, image.kind, copied, saved)
                toast(when {
                    saved && copied -> "Image enregistrée dans Photos → DictAI et copiée."
                    saved -> "Image enregistrée dans Photos → DictAI. Copie au presse-papier indisponible."
                    saveInGallery && copied -> "Image copiée ; enregistrement dans Photos impossible. Vérifiez l’espace disponible."
                    copied -> "Image copiée. Collez-la depuis Gboard."
                    else -> "Impossible de copier l’image. Vérifiez l’espace disponible puis réessayez."
                })
                if (saved && discardSource) toast("La note est limitée à 10 images ; cette capture reste disponible dans Photos → DictAI.")
                finishImageDelivery()
            }
        }
    }

    private fun finishImageDelivery() {
        imageDeliveryBusy = false
        refreshNoteImages()
        if (archiveAfterImageDelivery) {
            archiveAfterImageDelivery = false
            archiveOrShowNotes()
            return
        }
        if (activeRun?.finishAfterCapture == true && state == State.PAUSED) stopRec()
        val queuedNote = exportAfterImageDelivery
        exportAfterImageDelivery = null
        if (queuedNote != null && activeRun == null && activeNoteId == queuedNote && state == State.PAUSED) insertPausedMessage()
        if (messageAfterImageDelivery) {
            messageAfterImageDelivery = false
            insertPausedMessage()
        }
    }

    private fun replaceNoteText(text: String) {
        resetVocabularyLearning()
        val images = notes.get(activeNoteId)?.images.orEmpty() + draftStore.captures().mapNotNull { it.image }
        val projection = if (NoteImageMarkers.numbers(text).isNotEmpty()) {
            TranscriptImageBlocks.combine(TranscriptImageBlocks.fromNote(text, images), draftStore.captures())
        } else projectionForText(text)
        editableTranscript.anchor(projection.rawText())
        renderTranscriptProjection(projection, projection.rawText().length, projection.rawText().length)
        if (recoveredDraft != null || activeRun == null) recoveredDraft = projection.rawText()
        persistDraft(projection.rawText())
        tailFollower?.changed()
    }

    private fun refreshNoteImages() {
        val note = notes.get(activeNoteId)
        val noteImages = note?.let {
            val byNumber = it.images.associateBy { image -> image.number }
            NoteImageMarkers.readingOrder(it).mapNotNull(byNumber::get).let { ordered ->
                val orderedNumbers = ordered.map { image -> image.number }.toSet()
                ordered + it.images.filter { image -> image.number !in orderedNumbers }
            }
        }.orEmpty()
        val images = (noteImages + draftStore.captures().mapNotNull { it.image }).distinctBy { it.id }
        val pending = imageStore.pending()
        val acceptedRetry = pending?.takeIf { it.batch && it.accepted } ?: acceptedBatchRetry
        val stripPending = pending ?: acceptedBatchRetry
        val editable = isTranscriptEditable() && !imageDeliveryBusy
        val showStrip = images.isNotEmpty() || stripPending != null
        imageStripScroll?.visibility = if (showStrip) View.VISIBLE else View.GONE
        mediaButtons.forEach { button ->
            val current = button.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
            current.width = if (showStrip) (48 * resources.displayMetrics.density).toInt() else 0
            current.weight = if (showStrip) 0f else 1f
            button.layoutParams = current
        }
        mediaButtons.forEach { button ->
            button.isEnabled = editable && pending == null && acceptedBatchRetry == null
            button.alpha = if (button.isEnabled) 1f else .4f
        }
        val strip = imageStrip ?: return
        val pendingKey = stripPending?.let {
            "${it.id}:accepted=${it.accepted}:message=${it.message.orEmpty()}:error=${it.error.orEmpty()}"
        }
        val ids = images.map { "${it.id}:${it.number}" } + listOfNotNull(pendingKey)
        if (shownImageIds == ids && strip.childCount > 0) return
        shownImageIds = ids
        strip.removeAllViews()
        val dp = resources.displayMetrics.density
        if (images.isEmpty() || stripPending != null) strip.addView(TextView(this).apply {
            text = when {
                acceptedRetry != null -> "Ajout… ↻"
                stripPending != null -> "Capture… ×"
                else -> ""
            }; textSize = 11f; setTextColor(overlayPalette.inkMuted)
            minWidth = (48 * dp).toInt(); minHeight = (40 * dp).toInt()
            contentDescription = when {
                acceptedRetry != null -> "Réessayer l’ajout des images au texte"
                stripPending != null -> "Annuler la capture en attente"
                else -> ""
            }
            if (acceptedRetry != null) setOnClickListener { retryAcceptedBatchDelivery(acceptedRetry) }
            else if (pending != null) setOnClickListener {
                imageStore.fail(pending.id, "Capture annulée.")
                finishPendingImage()
            }
        })
        images.forEach { image ->
            val frame = FrameLayout(this)
            val thumb = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                contentDescription = "Image ${image.number}, ${image.kind.label}. Appuyer pour voir, maintenir pour les actions, dont Monter et Descendre."
                setOnClickListener { previewNoteImage(image) }
                setOnLongClickListener {
                    if (!hasImageCaptureInFlight() && !imageDeliveryBusy && isTranscriptEditable()) showFloatingMenu("Image ${image.number}", listOf(
                        MenuEntry("Copier l’image", {
                            dismissFloatingMenu()
                            copyCapturedImage(image)
                        }),
                        MenuEntry("Monter l’image", { moveNoteImage(image, NoteImageMove.UP) }),
                        MenuEntry("Descendre l’image", { moveNoteImage(image, NoteImageMove.DOWN) }),
                        MenuEntry("Déplacer au curseur", { moveImageBlockToCurrentCaret(image) }),
                        MenuEntry("Retirer cette image de la note", { removeNoteImage(image) }),
                        MenuEntry("Retour", ::dismissFloatingMenu),
                    ))
                    true
                }
            }
            frame.addView(thumb, FrameLayout.LayoutParams(-1, -1))
            frame.addView(TextView(this).apply {
                text = image.number.toString(); textSize = 10f; setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(0xBB000000.toInt()); setPadding((3 * dp).toInt(), 0, (3 * dp).toInt(), 0)
            }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
            strip.addView(frame, LinearLayout.LayoutParams((44 * dp).toInt(), (40 * dp).toInt()).apply { marginEnd = (4 * dp).toInt() })
            thread(name = "dictai-note-thumbnail") {
                val bitmap = runCatching { NoteImageStore.decode(imageStore.thumbnail(image.id), 160) }.getOrNull()
                main.post { if (!localEngineLifecycle.isDestroyed() && shownImageIds.any { it.startsWith(image.id + ":") }) thumb.setImageBitmap(bitmap) else bitmap?.recycle() }
            }
        }
    }

    private fun previewNoteImage(image: NoteImage) {
        if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return
        val dialogContext = overlayDialogContext()
        val view = android.widget.ImageView(dialogContext).apply {
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            minimumHeight = (200 * resources.displayMetrics.density).toInt()
        }
        val dialog = AlertDialog.Builder(dialogContext).setTitle("Image ${image.number} · ${image.kind.label}")
            .setView(view).setPositiveButton("Fermer", null).create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { view.setImageDrawable(null); if (formatDialog === dialog) formatDialog = null }
        dialog.show()
        thread(name = "dictai-note-preview") {
            val bitmap = runCatching { NoteImageStore.decode(imageStore.file(image.id), 1600) }.getOrNull()
            main.post { if (dialog.isShowing) view.setImageBitmap(bitmap) else bitmap?.recycle() }
        }
    }

    private fun moveNoteImage(image: NoteImage, direction: NoteImageMove) {
        if (!isTranscriptEditable() || imageDeliveryBusy || hasImageCaptureInFlight()) return
        // Flush the editor before reordering. The persisted note can lag behind liveText while
        // an edit callback is queued; moving from that stale value would silently overwrite it.
        val currentText = rawTranscriptText().ifEmpty { notes.get(activeNoteId)?.text.orEmpty() }
        val note = saveNoteWithCaptures(currentText)
        val currentImage = note.images.firstOrNull { it.id == image.id }
            ?: note.images.firstOrNull { it.number == image.number }
            ?: return
        val moved = NoteImageMarkers.move(note, currentImage.number, direction)
        dismissFloatingMenu()
        if (moved.text == note.text) {
            toast(if (direction == NoteImageMove.UP) "Image déjà en haut." else "Image déjà en bas.")
            return
        }
        notes.save(note.id, moved.text, note.images)
        replaceNoteText(moved.text)
        refreshNoteImages()
    }

    private fun moveImageBlockToCurrentCaret(image: NoteImage) {
        if (!isTranscriptEditable() || imageDeliveryBusy || hasImageCaptureInFlight()) return
        val projection = currentTranscriptProjection()
        val block = projection.blocks.firstOrNull { candidate -> candidate.images.any { it.id == image.id } } ?: return
        val editor = liveText ?: return
        val caret = projection.caretForEditor(editor.selectionEnd.coerceAtLeast(0))
        val moved = TranscriptImageBlocks.moveToCaret(projection, block.id, caret)
        dismissFloatingMenu()
        if (moved == projection) {
            toast("L’image est déjà à cet emplacement.")
            return
        }
        val movedBlock = moved.blocks.firstOrNull { it.id == block.id }
        val caretAfter = movedBlock?.let { target ->
            TranscriptImageCaret(target.rawOffset,
                moved.blocks.takeWhile { it.id != target.id }.count { it.rawOffset == target.rawOffset } + 1)
        }
        renderTranscriptProjection(moved, caret = caretAfter)
        persistDraft(moved.rawText())
        refreshNoteImages()
    }

    private fun removeNoteImage(image: NoteImage) {
        if (!isTranscriptEditable() || imageDeliveryBusy || hasImageCaptureInFlight()) return
        val note = notes.get(activeNoteId)
        val projection = currentTranscriptProjection()
        val block = projection.blocks.firstOrNull { candidate -> candidate.images.any { it.id == image.id } }
            ?: return
        val updated = TranscriptImageBlocks.removeImage(projection, block.id, image.id)
        dismissFloatingMenu()
        draftStore.forgetCaptures(setOf(image.id))
        if (note != null) notes.save(note.id, updated.serializedNoteText(), note.images.filterNot { it.id == image.id })
        renderTranscriptProjection(updated)
        persistDraft(updated.rawText())
        refreshNoteImages()
    }

    private fun exportNoteWithImages(automatic: Boolean = true) {
        if (!isTranscriptEditable() || hasImageCaptureInFlight()) return
        val run = activeRun
        if (run != null) {
            run.exportNote = true
            run.automaticNoteShare = automatic
            run.finishAfterPause = true
            if (state != State.PAUSING) stopRec()
        } else {
            val note = saveNoteWithCaptures(rawTranscriptText())
            replaceNoteText(note.text)
            activeNoteId = note.id
            draftStore.noteId = note.id
            launchNoteExport(note, automatic = automatic)
        }
    }

    private fun isDeviceUnlockedForExport(): Boolean {
        if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
            toast("Déverrouillez le téléphone pour exporter la note.")
            return false
        }
        return true
    }

    private fun launchNoteExport(note: TranscriptNote, automatic: Boolean = false) {
        if (exportPanel != null) return
        if (!isDeviceUnlockedForExport()) return
        val fromNotesMenu = floatingMenu != null
        dismissFloatingMenu()
        val editor = liveText
        exportResume = ExportResume(
            liveVisible = livePreviewVisible,
            panelHidden = panelHidden,
            panelExpanded = panelExpanded,
            purpose = purpose,
            activeNoteId = activeNoteId,
            recoveredDraft = recoveredDraft,
            selectionStart = editor?.selectionStart ?: -1,
            selectionEnd = editor?.selectionEnd ?: -1,
            fromNotesMenu = fromNotesMenu,
        )
        exportNoteId = note.id
        releaseTranscriptFocus()
        panelHidden = false
        requestPanelTransition()
        panelExpanded = true
        setLivePreviewVisible(true)
        val export = OverlayExportPanel(
            this,
            note,
            onBack = ::closeNoteExport,
            onFormat = { format -> prepareNoteExport(note, format) },
            onSave = { result -> openNoteExportBridge(result, note, share = false) },
            onShare = { result -> openNoteExportBridge(result, note, share = true) },
        )
        exportPanel = export
        livePanelBody?.let { host ->
            for (index in 0 until host.childCount) {
                val child = host.getChildAt(index)
                exportAccessibilityPrevious[child] = child.importantForAccessibility
                child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }
        livePanelBody?.addView(export, FrameLayout.LayoutParams(-1, -1))
        currentAnchor?.let(::positionLivePanel)
        prepareNoteExport(note, OverlayExportFormat.PDF, automatic)
    }

    private fun prepareNoteExport(
        note: TranscriptNote,
        format: OverlayExportFormat,
        automaticShare: Boolean = false,
    ) {
        val panel = exportPanel ?: return
        if (exportNoteId != note.id) return
        panel.showPreparing(format)
        exportController.prepare(note, format) { result ->
            if (exportPanel !== panel || exportNoteId != note.id) {
                result.getOrNull()?.directory?.deleteRecursively()
                return@prepare
            }
            result.fold(
                onSuccess = { ready ->
                    panel.showResult(ready)
                    if (automaticShare) openNoteExportBridge(ready, note, share = true)
                },
                onFailure = {
                    panel.showError(format, "Export impossible. La note est conservée ; réessayez.")
                },
            )
        }
    }

    private fun openNoteExportBridge(result: OverlayExportResult, note: TranscriptNote, share: Boolean) {
        if (!isDeviceUnlockedForExport()) return
        val action = if (share) "share" else "save"
        val bridgeToken = UUID.randomUUID().toString()
        exportBridgeToken = bridgeToken
        hideForExportBridge()
        val shareText = if (result.format == OverlayExportFormat.TEXT_IMAGES) NoteShareText.create(note)
            .takeIf { it.length <= 80_000 } else null
        val bridgeIntent = Intent(this, NoteExportActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("bridgeAction", action)
            .putExtra("exportDirectory", result.directory.absolutePath)
            .putExtra("exportFormat", result.format.name)
            .putExtra(NoteExportActivity.EXTRA_BRIDGE_TOKEN, bridgeToken)
        shareText?.let { bridgeIntent.putExtra("noteText", it) }
        runCatching {
            startActivity(bridgeIntent)
        }.onFailure {
            if (exportBridgeToken == bridgeToken) exportBridgeToken = null
            restoreAfterExportBridge()
            toast("Sélecteur de fichiers indisponible. La note est conservée.")
        }
    }

    private fun hideForExportBridge() {
        if (exportBridgeHidden) return
        exportBridgeHidden = true
        bridgeWasLiveVisible = livePreviewVisible
        bridgeWasContainerVisible = container?.visibility == View.VISIBLE
        container?.visibility = View.INVISIBLE
        livePanel?.visibility = View.GONE
        livePreviewVisible = false
        releaseTranscriptFocus()
    }

    private fun restoreAfterExportBridge() {
        if (!exportBridgeHidden) return
        exportBridgeToken = null
        exportBridgeHidden = false
        container?.visibility = if (bridgeWasContainerVisible) View.VISIBLE else View.GONE
        livePreviewVisible = bridgeWasLiveVisible
        livePanel?.visibility = if (bridgeWasLiveVisible) View.VISIBLE else View.GONE
        if (!localEngineLifecycle.isDestroyed() && bridgeWasLiveVisible && !overlaySuppressed && pillAttached) {
            val panel = livePanel
            val panelParams = liveParams
            if (panel != null && panelParams != null && !livePanelAdded) {
                runCatching {
                    (getSystemService(WINDOW_SERVICE) as WindowManager).addView(panel, panelParams)
                    livePanelAdded = true
                }
            }
            currentAnchor?.let(::positionLivePanel)
        }
    }

    private fun closeNoteExport() {
        val panel = exportPanel ?: return
        exportController.invalidate()
        panel.dispose()
        panel.parent?.let { (it as? ViewGroup)?.removeView(panel) }
        exportAccessibilityPrevious.forEach { (view, previous) -> view.importantForAccessibility = previous }
        exportAccessibilityPrevious.clear()
        exportPanel = null
        exportNoteId = null
        exportBridgeToken = null
        val resume = exportResume
        exportResume = null
        restoreAfterExportBridge()
        if (resume == null) {
            panelExpanded = false
            setLivePreviewVisible(false)
            return
        }
        panelExpanded = resume.panelExpanded
        panelHidden = resume.panelHidden
        purpose = resume.purpose
        activeNoteId = resume.activeNoteId
        recoveredDraft = resume.recoveredDraft
        if (resume.liveVisible) {
            requestPanelTransition()
            setLivePreviewVisible(true)
        } else setLivePreviewVisible(false)
        currentAnchor?.let(::positionLivePanel)
        val editor = liveText
        if (resume.selectionStart >= 0 && resume.selectionEnd >= 0 && editor != null) {
            editor.post {
                val start = resume.selectionStart.coerceIn(0, editor.length())
                val end = resume.selectionEnd.coerceIn(0, editor.length())
                runCatching { editor.setSelection(start, end) }
            }
        }
        if (resume.fromNotesMenu) showNotesOverlay(notesView)
    }

    /** Explicit note action promotes the draft's images and inserts their positional references. */
    private fun saveNoteWithCaptures(text: String): TranscriptNote {
        purpose = DictationPurpose.NOTE
        draftStore.purpose = purpose
        val raw = TranscriptImageBlocks.rawText(text)
        draftStore.save(raw)
        val projection = projectionForText(raw)
        val attachedIds = noteImagesIn(projection).map { it.id }.toSet()
        draftStore.syncVisibleCaptures(attachedIds)
        val note = notes.save(activeNoteId, projection.serializedNoteText(), noteImagesIn(projection))
        draftStore.detachCaptures(draftStore.captures().mapNotNull { it.image?.id }
            .toSet() - acceptedBatchImageIds())
        activeNoteId = note.id
        draftStore.noteId = note.id
        draftStore.save(raw)
        recoveredDraft = raw
        // A location is requested once after an explicit archive. Autosaves of
        // this note never set the pending flag again, and an export can finish
        // before the list is shown without losing the note.
        if (notes.folders().isNotEmpty() && notes.needsInitialFolderChoice(note.id)) {
            pendingFolderChoiceNoteId = note.id
        }
        return note
    }

    private fun persistDraft(text: String) {
        val raw = TranscriptImageBlocks.rawText(text)
        draftStore.purpose = purpose
        asyncDraftPersister.schedule(raw)
        val projection = projectionForText(raw)
        draftStore.syncProjection(projection.blocks)
        activeNoteId?.let { id ->
            val images = noteImagesIn(projection)
            notes.save(id, projection.serializedNoteText(), images)
            if (purpose == DictationPurpose.NOTE) {
                draftStore.detachCaptures(draftStore.captures().mapNotNull { it.image?.id }
                    .toSet() - acceptedBatchImageIds())
            }
        }
        if (recoveredDraft != null || activeRun == null) recoveredDraft = raw
    }

    private fun clearOpenDraft() {
        if (hasImageCaptureInFlight()) {
            toast("Terminez l’ajout des images en attente avant de fermer le brouillon.")
            return
        }
        invalidateNoteInsertion()
        exportAfterImageDelivery = null
        archiveAfterImageDelivery = false
        tapCoordinator.reset()
        recoveredDraft = null
        activeNoteId = null
        purpose = DictationPurpose.MESSAGE
        asyncDraftPersister.cancelPending()
        draftStore.clear()
        refreshNoteImages()
        setLivePreviewVisible(false)
        setState(if (micArmed) State.IDLE else State.MIC_UNARMED)
    }

    private fun cancelPausedNote() {
        if (localEngineLifecycle.isDestroyed()) return
        if (imageDeliveryBusy) { main.postDelayed({ cancelPausedNote() }, 60); return }
        if (hasImageCaptureInFlight()) {
            toast("Terminez l’ajout des images en attente avant de fermer le brouillon.")
            return
        }
        tapCoordinator.reset()
        val run = activeRun
        if (run != null) {
            run.resumeAfterPause = false
            requestCancellation(run)
        } else {
            clearOpenDraft()
            toast("Dictée fermée. Les notes enregistrées sont conservées.")
        }
    }

    private fun archiveOrShowNotes() {
        invalidateNoteInsertion()
        tapCoordinator.reset()
        // The intent changes immediately, even when a photo or final ASR result is pending.
        if (activeRun != null || recoveredDraft != null) {
            purpose = DictationPurpose.NOTE
            draftStore.purpose = purpose
            activeRun?.let { it.archiveAsNote = true; it.reviewNoteInsertionAfterFinish = false }
        }
        if (hasImageCaptureInFlight() || imageDeliveryBusy) { archiveAfterImageDelivery = true; return }
        if (state == State.TRANSCRIBING || state == State.CANCELLING) {
            toast("Patientez jusqu’à la fin du traitement.")
            return
        }
        val run = activeRun
        if (run != null) {
            run.archiveAsNote = true
            run.resumeAfterPause = false
            if (state != State.PAUSING) stopRec()
        } else if (recoveredDraft != null) {
            val saved = saveNoteWithCaptures(rawTranscriptText())
            clearOpenDraft()
            showSavedNoteLocation(saved)
        } else showNotesOverlay()
    }

    private fun showSavedNoteLocation(note: TranscriptNote) {
        showNotesOverlay(noteListLocation(notes.get(note.id) ?: note))
    }

    private fun noteListLocation(note: TranscriptNote): OverlayNavigationLoader.NotesView = when {
        note.folderId != null -> OverlayNavigationLoader.NotesView.Folder(note.folderId)
        notesView == OverlayNavigationLoader.NotesView.Unfiled -> OverlayNavigationLoader.NotesView.Unfiled
        else -> OverlayNavigationLoader.NotesView.Root
    }

    private fun openNote(note: TranscriptNote) {
        if (activeRun != null || hasImageCaptureInFlight()) return
        invalidateNoteInsertion()
        releaseTranscriptFocus()
        resetVocabularyLearning()
        dismissFloatingMenu()
        notesView = noteListLocation(note)
        purpose = DictationPurpose.NOTE
        draftStore.purpose = purpose
        activeNoteId = note.id
        draftStore.noteId = note.id
        val projection = TranscriptImageBlocks.combine(
            TranscriptImageBlocks.fromNote(note.text, note.images),
            draftStore.captures(),
        )
        recoveredDraft = projection.rawText()
        editableTranscript.clear()
        editableTranscript.edit(projection.rawText())
        renderTranscriptProjection(projection, projection.rawText().length, projection.rawText().length)
        liveText?.isEnabled = true
        liveText?.hint = "Écrivez ici, ou appuyez sur la pastille pour dicter"
        refreshNoteImages()
        persistDraft(projection.rawText())
        panelHidden = false
        setState(State.PAUSED)
        setLivePreviewVisible(true)
    }

    private fun insertPausedMessage() {
        if (purpose == DictationPurpose.NOTE) { requestNoteInsertion(); return }
        if (!isTranscriptEditable()) return
        if (hasImageCaptureInFlight()) { toast("Terminez l’ajout des images en attente."); return }
        if (imageDeliveryBusy) { messageAfterImageDelivery = true; return }
        tapCoordinator.reset()
        val text = rawTranscriptText()
        val run = activeRun
        if (run != null) {
            run.finishAfterPause = true
            if (state != State.PAUSING) stopRec()
            return
        }
        panelHidden = true
        setLivePreviewVisible(false)
        // Reserve export so a resume tap cannot race the delayed draft cleanup.
        setState(State.TRANSCRIBING)
        // Let focus return to the underlying app before resolving its text field.
        main.post {
            if (localEngineLifecycle.isDestroyed() || purpose != DictationPurpose.MESSAGE || state != State.TRANSCRIBING) return@post
            val result = executeInsertion(text, preserveImageClipboard)
            injectionFeedbackMessage(result)?.let(::toast)
            if (result != InjectionResult.Failed) {
                preserveImageClipboard = false
                clearOpenDraft()
            }
            else {
                setState(State.PAUSED)
                panelHidden = false
                setLivePreviewVisible(true)
            }
        }
    }

    private fun invalidateNoteInsertion() {
        noteInsertionGate.invalidate()
        noteInsertionDialog?.dismiss()
        noteInsertionDialog = null
    }

    private fun requestNoteInsertion() {
        if (purpose != DictationPurpose.NOTE || !isTranscriptEditable()) return
        if (imageDeliveryBusy || hasImageCaptureInFlight()) { toast("Terminez l’ajout des images avant d’insérer le texte."); return }
        invalidateNoteInsertion()
        tapCoordinator.reset()
        activeRun?.let { run ->
            // Finishing prepares a review. It never grants permission to insert its later result.
            run.reviewNoteInsertionAfterFinish = true
            run.resumeAfterPause = false
            run.finishAfterPause = true
            if (state != State.PAUSING) stopRec()
            return
        }
        val note = saveNoteWithCaptures(rawTranscriptText())
        replaceNoteText(note.text)
        confirmNoteInsertion(note)
    }

    private fun confirmNoteInsertion(note: TranscriptNote) {
        if (purpose != DictationPurpose.NOTE || activeRun != null || state != State.PAUSED) return
        invalidateNoteInsertion()
        val rawNoteText = TranscriptImageBlocks.fromNote(note.text, note.images).rawText()
        val request = noteInsertionGate.request(note.id, rawNoteText)
            ?: run { toast("La note ne contient pas de texte à insérer."); return }
        releaseTranscriptFocus()
        var approved = false
        val dialog = AlertDialog.Builder(overlayDialogContext())
            .setTitle("Insérer le texte ?")
            .setMessage("Le texte ci-dessous sera déposé dans le champ de l’application ouverte. Votre note restera enregistrée. Pour transmettre les images, utilisez l’export.\n\n$rawNoteText")
            .setNegativeButton("Rester dans la note", null)
            .setPositiveButton("Insérer le texte") { _, _ ->
                approved = true
                // Reserve this one operation while focus returns to the underlying application.
                liveText?.isEnabled = false
                setState(State.TRANSCRIBING)
                releaseTranscriptFocus()
                main.post {
                    if (localEngineLifecycle.isDestroyed() || purpose != DictationPurpose.NOTE ||
                        activeRun != null || state != State.TRANSCRIBING) { noteInsertionGate.invalidate(); return@post }
                    val text = noteInsertionGate.consume(request, activeNoteId, rawTranscriptText())
                    if (text != null) {
                        val result = executeInsertion(text, preserveImageClipboard)
                        if (result != InjectionResult.Failed) preserveImageClipboard = false
                        toast(injectionFeedbackMessage(result) ?: "Texte inséré. Votre note est conservée.")
                    }
                    liveText?.isEnabled = true
                    setState(State.PAUSED)
                    panelHidden = false
                    setLivePreviewVisible(true)
                }
            }.create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.setOnDismissListener {
            if (!approved) noteInsertionGate.invalidate()
            if (noteInsertionDialog === dialog) noteInsertionDialog = null
        }
        noteInsertionDialog = dialog
        dialog.show()
    }

    private data class MenuEntry(
        val label: String, val click: () -> Unit, val longClick: (() -> Unit)? = null,
        val subtitle: String? = null, val metadata: String? = null,
        val trailingAction: (() -> Unit)? = null, val enabled: Boolean = true,
    )

    private fun dismissFloatingMenu() {
        notesMenuVisible = false
        floatingMenu?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        floatingMenu = null
    }

    private fun showFloatingMenu(title: String, entries: List<MenuEntry>, above: Boolean = false, goBack: (() -> Unit)? = null) {
        dismissFloatingMenu()
        if (overlaySuppressed || !pillAttached) return
        releaseTranscriptFocus()
        val dp = resources.displayMetrics.density
        val screen = screenRect()
        val width = minOf((320 * dp).toInt(), screen.width)
        val height = minOf(((entries.sumOf { if (it.metadata != null) 144 else 64 }.coerceAtLeast(64) + 56) * dp).toInt(), (screen.height * .65f).toInt())
        val root = object : LinearLayout(this) {
            private val backGesture = RightSwipeBackGesture(this@OverlayService)
            override fun dispatchTouchEvent(event: MotionEvent): Boolean = backGesture.dispatch(
                event,
                canBegin = { goBack != null },
                dispatchToChildren = { super.dispatchTouchEvent(it) },
                goBack = { goBack?.invoke() },
            )
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = 24 * dp; setColor(overlayPalette.surface); setStroke(dp.toInt().coerceAtLeast(1), overlayPalette.stroke) }
            setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), (6 * dp).toInt())
        }
        root.addView(TextView(this).apply {
            text = "$title   ×"; textSize = 21f; setTextColor(overlayPalette.ink); gravity = Gravity.CENTER
            runCatching { typeface = resources.getFont(R.font.caveat) }
            contentDescription = "$title. Fermer le menu"
            setOnClickListener { dismissFloatingMenu() }
        }, LinearLayout.LayoutParams(-1, (50 * dp).toInt()))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = if (entry.trailingAction == null) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (56 * dp).toInt()
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(overlayWithAlpha(overlayPalette.green, 0x44)),
                    GradientDrawable().apply { cornerRadius = 18 * dp; setColor(overlayPalette.raised) }, null)
                contentDescription = listOfNotNull(entry.label, entry.subtitle, entry.metadata).joinToString(". ")
                isFocusable = true
                isEnabled = entry.enabled
                alpha = if (entry.enabled) 1f else .62f
                if (entry.enabled) setOnClickListener { entry.click() }
                entry.longClick?.let { action -> setOnLongClickListener { action(); true } }
            }
            val textHost = if (entry.trailingAction == null) row else LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun line(value: String, size: Float, color: Int, bold: Boolean = false, spacing: Int = 0) {
                textHost.addView(TextView(this).apply {
                    text = value; textSize = size; setTextColor(color)
                    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (spacing * dp).toInt() })
            }
            line(entry.label, 16f, overlayPalette.ink, bold = entry.metadata != null)
            entry.subtitle?.takeIf { it.isNotBlank() }?.let { line(it, 14f, overlayPalette.inkMuted, spacing = 6) }
            entry.metadata?.let { line(it, 12f, overlayPalette.green, spacing = 8) }
            entry.trailingAction?.let { action ->
                row.addView(textHost, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(TextView(this).apply {
                    text = "⋮"; textSize = 24f; gravity = Gravity.CENTER
                    setTextColor(overlayPalette.ink)
                    contentDescription = "Actions pour ${entry.label}"
                    isClickable = true; isFocusable = true
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
            }
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                leftMargin = (4 * dp).toInt(); rightMargin = (4 * dp).toInt(); bottomMargin = (6 * dp).toInt()
            })
        }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val bounds = FloatingMenuPlacement.bounds(pillRect(params ?: return), screen, width, height, (6 * dp).toInt(), above)
        val layout = WindowManager.LayoutParams(bounds.width, bounds.height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = bounds.x; y = bounds.y }
        root.setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) { dismissFloatingMenu(); true } else false }
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).addView(root, layout); floatingMenu = root }
        catch (_: Exception) { toast("Impossible d’afficher le menu flottant.") }
    }

    private fun showNotesOverlay(view: OverlayNavigationLoader.NotesView = OverlayNavigationLoader.NotesView.Root) {
        if (!refreshingSyncedNotesMenu) PreferenceSyncCoordinator.get(this).requestSync()
        if (hasImageCaptureInFlight()) { toast("Terminez l’ajout des images en attente."); return }
        val actualView = when (view) {
            is OverlayNavigationLoader.NotesView.Folder -> if (notes.getFolder(view.id) == null) OverlayNavigationLoader.NotesView.Root else view
            else -> view
        }
        notesView = actualView
        // Immediate haptic feedback
        vibrate(15)
        // Load asynchronously with generation-based stale-result rejection
        navigationLoader.loadNotes(actualView) { snapshot ->
            if (snapshot.actualView != notesView) return@loadNotes // Stale result
            val entries = mutableListOf<MenuEntry>()
            when (snapshot.actualView) {
                OverlayNavigationLoader.NotesView.Root -> {
                    entries += MenuEntry("＋ Nouvelle note", ::createNewNoteFromNotes)
                    entries += MenuEntry("＋ Nouveau dossier", { createFolderDialog(OverlayNavigationLoader.NotesView.Root) })
                    if (snapshot.folders.isEmpty()) {
                        appendNoteEntries(entries, snapshot.notes, OverlayNavigationLoader.NotesView.Root)
                    } else {
                        snapshot.folders.forEach { folderSummary ->
                            val folder = notes.getFolder(folderSummary.id)
                            val actions = folder?.let { f -> { showFolderActions(f) } }
                            entries += MenuEntry(
                                folderSummary.name,
                                { showNotesOverlay(OverlayNavigationLoader.NotesView.Folder(folderSummary.id)) },
                                longClick = actions,
                                subtitle = if (folderSummary.count == 0) "Dossier vide" else "${folderSummary.count} note${if (folderSummary.count > 1) "s" else ""}",
                                trailingAction = actions,
                            )
                        }
                        val actions = { showNotesOverlay(OverlayNavigationLoader.NotesView.Unfiled) }
                        entries += MenuEntry(
                            "Sans dossier", actions,
                            subtitle = if (snapshot.unfiledCount == 0) "Aucune note" else "${snapshot.unfiledCount} note${if (snapshot.unfiledCount > 1) "s" else ""}",
                        )
                    }
                }
                OverlayNavigationLoader.NotesView.Unfiled -> {
                    entries += MenuEntry("← Mes dossiers", { showNotesOverlay(OverlayNavigationLoader.NotesView.Root) })
                    entries += MenuEntry("＋ Nouvelle note", { createBlankNote(folderId = null, classify = true) })
                    appendNoteEntries(entries, snapshot.notes, OverlayNavigationLoader.NotesView.Unfiled)
                }
                is OverlayNavigationLoader.NotesView.Folder -> {
                    val folder = notes.getFolder(snapshot.actualView.id) ?: return@loadNotes showNotesOverlay(OverlayNavigationLoader.NotesView.Root)
                    entries += MenuEntry("← Mes dossiers", { showNotesOverlay(OverlayNavigationLoader.NotesView.Root) })
                    entries += MenuEntry("＋ Nouvelle note", { createBlankNote(folder.id, classify = true) })
                    appendNoteEntries(entries, snapshot.notes, snapshot.actualView)
                }
            }
            if (entries.size == 2 && !snapshot.hasAnyNotes && snapshot.actualView == OverlayNavigationLoader.NotesView.Root) {
                entries += MenuEntry("Aucune note enregistrée", {}, subtitle = "Les notes apparaîtront ici après Terminer.", enabled = false)
            }
            val title = when (snapshot.actualView) {
                OverlayNavigationLoader.NotesView.Root -> "Mes notes"
                OverlayNavigationLoader.NotesView.Unfiled -> "Sans dossier"
                is OverlayNavigationLoader.NotesView.Folder -> notes.getFolder(snapshot.actualView.id)?.name ?: "Mes notes"
            }
            if (snapshot.actualView == OverlayNavigationLoader.NotesView.Root) {
                entries += MenuEntry("Historique des dictées", {
                    dismissFloatingMenu()
                    startActivity(Intent(this@OverlayService, DictationHistoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                })
            }
            showFloatingMenu(title, entries, goBack = if (snapshot.actualView == OverlayNavigationLoader.NotesView.Root) null else {
                { showNotesOverlay(OverlayNavigationLoader.NotesView.Root) }
            })
            notesMenuVisible = floatingMenu != null
            maybePromptFolderChoice()
        }
    }

    private fun showQuickFormatMenu() {
        // Immediate haptic feedback
        vibrate(15)
        // Load asynchronously with generation-based stale-result rejection
        navigationLoader.loadQuickFormat { snapshot ->
            val installed = snapshot.lfmInstalled
            val current = formatSession.currentMode()
            fun entry(format: PostProcessingFormat, subtitle: String): MenuEntry {
                val prefix = if (current.id == format.id) "✓ " else ""
                return MenuEntry("$prefix${format.name}", {
                    when (val r = formatSession.select(format, installed)) {
                        is DictationFormatSessionController.SelectionResult.Applied -> {
                            if (format.id != "normal") LfmFormatEngine.warm(this@OverlayService)
                            toast("Prochaine dictée : ${r.format.name}")
                            dismissFloatingMenu()
                        }
                        is DictationFormatSessionController.SelectionResult.RequiresModelDownload -> {
                            dismissFloatingMenu()
                            toast("Téléchargez DictAI LFM2.5 350M pour ce mode")
                            startActivity(Intent(this@OverlayService, LocalLlmSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }, subtitle = subtitle)
            }
            val recovered: MeetingCheckpoint? = snapshot.recoveredMeeting
            val meetingEntry = MenuEntry("Réunion longue (structurée)", {
                meetingModeActive = true
                purpose = DictationPurpose.NOTE
                draftStore.purpose = purpose
                val sessionId = recovered?.sessionId ?: java.util.UUID.randomUUID().toString()
                activeMeetingSessionId = sessionId
                runCatching { meetingSessionStore.startOrResume(sessionId) }
                dismissFloatingMenu()
                toast("Réunion longue activée — prochain enregistrement dans Réunions")
                if (state == State.IDLE || state == State.MIC_UNARMED) startRec()
            }, subtitle = "Checkpoints auto · dossier Réunions")
            val recoveredEntry = recovered?.let { draft: MeetingCheckpoint ->
                MenuEntry("Finaliser la réunion récupérée (${draft.paragraphs.size} §)", {
                    finalizeRecoveredMeeting(draft)
                }, subtitle = "Checkpoint restauré · dossier Réunions")
            }
            val entries = mutableListOf(
                entry(PostProcessingFormats.normal, "TinyASR + vocabulaire · instantané"),
                entry(PostProcessingFormats.list, if (installed) "DictAI LFM2.5 local · 1 dictée" else "Télécharger DictAI LFM2.5 350M (~219 Mo)"),
                entry(PostProcessingFormats.email, if (installed) "DictAI LFM2.5 local · 1 dictée" else "Télécharger DictAI LFM2.5 350M (~219 Mo)"),
                meetingEntry,
            )
            recoveredEntry?.let { entries += it }
            entries += MenuEntry("Mes notes & historique", { showNotesOverlay(OverlayNavigationLoader.NotesView.Root) }, subtitle = "Notes, dossiers et historique")
            showFloatingMenu("Mode de dictée", entries)
        }
    }

    private fun appendNoteEntries(entries: MutableList<MenuEntry>, values: List<TranscriptNote>, returnView: OverlayNavigationLoader.NotesView) {
        if (values.isEmpty()) {
            entries += MenuEntry(
                "Aucune note dans ce dossier", {}, subtitle = "Les notes apparaîtront ici après Terminer.", enabled = false,
            )
            return
        }
        values.forEach { note ->
            val excerpt = note.text.replace(Regex("\\s+"), " ").take(140)
            val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                .format(java.util.Date(note.updatedAt))
            val metadata = "Modifiée le $date" + if (note.images.isEmpty()) "" else " · ${note.images.size} image${if (note.images.size > 1) "s" else ""}"
            val actions = { showNoteActions(note, returnView) }
            entries += MenuEntry(
                note.title, { openNote(note) }, actions,
                subtitle = excerpt.ifBlank { "Note vide · Touchez pour écrire" }, metadata = metadata,
                trailingAction = actions,
            )
        }
    }

    private fun showNoteActions(note: TranscriptNote, returnView: OverlayNavigationLoader.NotesView) {
        showFloatingMenu(note.title, listOf(
            MenuEntry("Partager / exporter · texte et images", { launchNoteExport(note) }),
            MenuEntry("Renommer", { renameNote(note, returnView) }),
            MenuEntry("Déplacer vers…", { chooseNoteFolder(note, returnView) }),
            MenuEntry("Supprimer", { notes.delete(note.id); showNotesOverlay(returnView) }),
            MenuEntry("Retour aux notes", { showNotesOverlay(returnView) }),
        ))
    }

    private fun showFolderActions(folder: NoteFolder) {
        showFloatingMenu(folder.name, listOf(
            MenuEntry("Renommer le dossier", { renameFolderDialog(folder) }),
            MenuEntry("Supprimer le dossier", { confirmDeleteFolder(folder) }),
            MenuEntry("Retour aux dossiers", { showNotesOverlay(OverlayNavigationLoader.NotesView.Root) }),
        ))
    }

    private fun renameNote(note: TranscriptNote, returnView: OverlayNavigationLoader.NotesView = notesView) {
        dismissFloatingMenu()
        val dialogContext = overlayDialogContext()
        val input = EditText(dialogContext).apply { setText(note.title); setSingleLine(); selectAll() }
        val dialog = AlertDialog.Builder(dialogContext).setTitle("Renommer la note").setView(input)
            .setPositiveButton("Enregistrer") { _, _ -> notes.rename(note.id, input.text.toString()); showNotesOverlay(returnView) }
            .setNegativeButton("Annuler") { _, _ -> showNotesOverlay(returnView) }.create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { formatDialog = null }
        dialog.show()
    }

    private fun createFolderDialog(returnView: OverlayNavigationLoader.NotesView) {
        dismissFloatingMenu()
        val dialogContext = overlayDialogContext()
        val input = EditText(dialogContext).apply {
            hint = "Nom du dossier"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val dialog = AlertDialog.Builder(dialogContext).setTitle("Nouveau dossier").setView(input)
            .setPositiveButton("Créer") { _, _ ->
                val folder = notes.createFolder(input.text.toString())
                if (folder == null) toast("Nom vide ou dossier déjà existant.")
                showNotesOverlay(returnView)
            }
            .setNegativeButton("Annuler") { _, _ -> showNotesOverlay(returnView) }.create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { formatDialog = null }
        dialog.show()
    }

    private fun renameFolderDialog(folder: NoteFolder) {
        dismissFloatingMenu()
        val dialogContext = overlayDialogContext()
        val input = EditText(dialogContext).apply { setText(folder.name); setSingleLine(); selectAll() }
        val dialog = AlertDialog.Builder(dialogContext).setTitle("Renommer le dossier").setView(input)
            .setPositiveButton("Enregistrer") { _, _ ->
                if (notes.renameFolder(folder.id, input.text.toString()) == null) toast("Nom vide ou dossier déjà existant.")
                showNotesOverlay(OverlayNavigationLoader.NotesView.Root)
            }
            .setNegativeButton("Annuler") { _, _ -> showNotesOverlay(OverlayNavigationLoader.NotesView.Root) }.create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { formatDialog = null }
        dialog.show()
    }

    private fun confirmDeleteFolder(folder: NoteFolder) {
        dismissFloatingMenu()
        val dialog = AlertDialog.Builder(overlayDialogContext())
            .setTitle("Supprimer « ${folder.name} » ?")
            .setMessage("Les notes resteront conservées dans « Sans dossier ».")
            .setNegativeButton("Annuler") { _, _ -> showNotesOverlay(OverlayNavigationLoader.NotesView.Root) }
            .setPositiveButton("Supprimer") { _, _ -> notes.deleteFolder(folder.id); showNotesOverlay(OverlayNavigationLoader.NotesView.Root) }
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { formatDialog = null }
        dialog.show()
    }

    private fun createNewNoteFromNotes() {
        if (notes.folders().isEmpty()) createBlankNote(folderId = null, classify = false)
        else showFolderChoiceDialog(
            title = "Où ranger la nouvelle note ?",
            cancelLabel = "Sans dossier",
            onChoice = { folderId -> createBlankNote(folderId, classify = true) },
            onCancel = { createBlankNote(folderId = null, classify = true) },
        )
    }

    private fun createBlankNote(folderId: String?, classify: Boolean) {
        val note = notes.save(null, "", folderId = folderId)
        val classified = if (classify) notes.chooseFolder(note.id, folderId) ?: note else note
        openNote(classified)
    }

    private fun chooseNoteFolder(note: TranscriptNote, returnView: OverlayNavigationLoader.NotesView) {
        showFolderChoiceDialog(
            title = "Déplacer « ${note.title} »",
            cancelLabel = "Annuler",
            onChoice = { folderId ->
                notes.chooseFolder(note.id, folderId)
                showNotesOverlay(returnView)
            },
        )
    }

    private fun showFolderChoiceDialog(
        title: String,
        cancelLabel: String,
        onChoice: (String?) -> Unit,
        onCancel: (() -> Unit)? = null,
    ) {
        val folders = notes.folders()
        val labels = listOf("Sans dossier") + folders.map { it.name } + "＋ Nouveau dossier"
        val dialog = AlertDialog.Builder(overlayDialogContext())
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, index ->
                when {
                    index == 0 -> onChoice(null)
                    index <= folders.lastIndex + 1 -> onChoice(folders[index - 1].id)
                    else -> createFolderDialogForChoice(onChoice, onCancel)
                }
            }
            .setNegativeButton(cancelLabel) { _, _ -> onCancel?.invoke() }
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { if (formatDialog === dialog) formatDialog = null }
        dialog.show()
    }

    private fun createFolderDialogForChoice(onChoice: (String?) -> Unit, onCancel: (() -> Unit)? = null) {
        val dialogContext = overlayDialogContext()
        val input = EditText(dialogContext).apply { hint = "Nom du dossier"; setSingleLine() }
        val dialog = AlertDialog.Builder(dialogContext).setTitle("Nouveau dossier").setView(input)
            .setPositiveButton("Créer") { _, _ ->
                val folder = notes.createFolder(input.text.toString())
                if (folder == null) toast("Nom vide ou dossier déjà existant.") else onChoice(folder.id)
            }
            .setNegativeButton("Annuler") { _, _ -> onCancel?.invoke() }.create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        formatDialog = dialog
        dialog.setOnDismissListener { if (formatDialog === dialog) formatDialog = null }
        dialog.show()
    }

    private fun maybePromptFolderChoice() {
        val noteId = pendingFolderChoiceNoteId ?: return
        if (!notes.needsInitialFolderChoice(noteId)) {
            pendingFolderChoiceNoteId = null
            return
        }
        val note = notes.get(noteId) ?: run { pendingFolderChoiceNoteId = null; return }
        showFolderChoiceDialog(
            title = "Où ranger « ${note.title} » ?",
            cancelLabel = "Plus tard",
            onChoice = { folderId ->
                notes.chooseFolder(note.id, folderId)
                pendingFolderChoiceNoteId = null
                showSavedNoteLocation(notes.get(note.id) ?: note)
            },
        )
    }

    private fun openApp() = startActivity(
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

    private fun toast(s: String) { main.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() } }

    private class AndroidRecordingRecorder(
        val audioRecord: AudioRecord,
    ) : RecordingRecorder {
        override val isInitialized: Boolean
            get() = audioRecord.state == AudioRecord.STATE_INITIALIZED

        override val isRecording: Boolean
            get() = audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING

        override fun startRecording() = audioRecord.startRecording()
        override fun stop() = audioRecord.stop()
        override fun release() = audioRecord.release()
    }

    override fun onDestroy() {
        asyncDraftPersister.flushNow(rawTranscriptText())
        isRunning = false
        suppressionController?.stop()
        suppressionController = null
        PreferenceSyncCoordinator.get(this).unobserveData(synchronizedData)
        invalidateNoteInsertion()
        resetVocabularyLearning()
        cancelPanelTransition()
        exportController.close()
        exportPanel?.let { panel -> panel.dispose(); panel.parent?.let { (it as? ViewGroup)?.removeView(panel) } }
        exportAccessibilityPrevious.forEach { (view, previous) -> view.importantForAccessibility = previous }
        exportAccessibilityPrevious.clear()
        exportPanel = null
        exportNoteId = null
        exportBridgeToken = null
        exportResume = null
        restoreAfterExportBridge()
        mediaButtons.clear()
        imageStrip = null
        imageStripScroll = null
        mediaToolbar = null
        dismissFloatingMenu()
        formatDialog?.dismiss()
        micArmed = false
        state = State.IDLE
        tapCoordinator.reset()
        val runToCancel = activeRun
        runToCancel?.captureGate?.pause()
        runToCancel?.finalPublication?.cancel()
        runToCancel?.cancellation?.cancel()
        activeRun = null
        val recorderToRelease = audioRecord
        val recordingThreadToJoin = recordThread
        try { recorderToRelease?.stop() } catch (_: Throwable) {}
        audioRecord = null
        val releaseResident = localEngineLifecycle.destroy {
            asrEngine = null
            loadedModelName = null
        }
        val sessionToCancel = asrSession ?: runToCancel?.session
        asrSession = null
        if (releaseResident) {
            dispatchResidentClose(close = {
                joinUninterruptibly(recordingThreadToJoin)
                joinUninterruptibly(runToCancel?.pauseWorker)
                runToCancel?.completion?.awaitWorkerIfStarted()
                try { recorderToRelease?.release() } catch (_: Throwable) {}
                while (sessionToCancel != null && !sessionToCancel.cancelAndAwait()) {
                    // Keep the resident engine alive until the cancelled native session really exits.
                }
                residentAsrEngine.close()
            })
        } else {
            sessionToCancel?.cancel()
            try { recorderToRelease?.release() } catch (_: Throwable) {}
        }
        main.removeCallbacksAndMessages(null)
        try { hideScreenshotBatchBar() } catch (_: Exception) {}
        try { wave?.stop() } catch (_: Exception) {}
        try { loader?.stop() } catch (_: Exception) {}
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (livePanelAdded) {
            runCatching { livePanel?.let { wm.removeViewImmediate(it) } }
            livePanelAdded = false
        }
        if (pillAttached) {
            runCatching { container?.let { wm.removeViewImmediate(it) } }
            pillAttached = false
        }
        tailFollower?.reset(); tailFollower = null
        container = null; pill = null; wave = null; loader = null; pauseIndicator = null; gestureHint = null; stateIndicator = null; liveText = null; liveScroll = null; panelExpandButton = null; panelTitle = null; panelMoveHandle = null; panelResizeHandles.clear(); imageStripScroll = null; livePanelBody = null; bubblePointer = null; livePanel = null; liveParams = null; panelEdge = null; panelBodyRect = null; panelGestureStartRect = null; panelGestureStartScreen = null; panelGestureLastX = 0f; panelGestureLastY = 0f; panelGestureHandle = null; reducedPanelRect = null; reducedPanelRectScreen = null; pillPositionBeforeKeyboard = null
        super.onDestroy()
    }

    private fun joinUninterruptibly(thread: Thread?) {
        var interrupted = false
        while (thread?.isAlive == true) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
