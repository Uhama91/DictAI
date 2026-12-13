package com.kafkasl.phonewhisper

import android.content.Context
import android.os.Handler
import android.os.Looper

internal class OverlaySuppressionController(
    private val context: Context,
    private val onDetachChanged: (shouldDetach: Boolean, reasons: Set<SuppressionReason>) -> Unit
) {
    private val prefs = OverlaySuppressionPrefs(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    @Volatile private var cameraActive = false
    private var lastDecision: SuppressionDecision? = null

    private val cameraMonitor = CameraActivityMonitor(context) { active ->
        if (stopped) return@CameraActivityMonitor
        cameraActive = active
        evaluateAndDispatch()
    }

    private val packageObserver: (String?) -> Unit = { _ ->
        if (!stopped) evaluateAndDispatch()
    }

    private val stateObserver: () -> Unit = {
        if (!stopped) evaluateAndDispatch()
    }

    private val evaluateRunnable = Runnable {
        if (!stopped) dispatchIfChanged()
    }

    init {
        OverlaySuppressionBridge.observeForegroundPackage(packageObserver)
        OverlaySuppressionBridge.observeStateChanges(stateObserver)
        lastDecision = computeDecision()
    }

    private fun computeDecision(): SuppressionDecision {
        val state = OverlaySuppressionState(
            manualHidden = prefs.manualHidden,
            autoHideOnPermissionDialogs = prefs.autoHideOnPermissionDialogs,
            autoHideOnCamera = prefs.autoHideOnCamera,
            activeForegroundPackage = OverlaySuppressionBridge.currentForegroundPackage(),
            ownPackageName = context.packageName,
            cameraInUseByOtherApp = cameraActive,
            ownCameraActive = NoteCameraActivity.isActive,
            excludedPackages = prefs.excludedPackages
        )
        return OverlaySuppressionPolicy.evaluate(state)
    }

    fun currentDecision(): SuppressionDecision {
        val decision = computeDecision()
        lastDecision = decision
        return decision
    }

    fun evaluateNow(): SuppressionDecision {
        if (stopped) return lastDecision ?: computeDecision()
        mainHandler.removeCallbacks(evaluateRunnable)
        return dispatchIfChanged()
    }

    fun evaluateAndDispatch() {
        if (stopped) return
        mainHandler.removeCallbacks(evaluateRunnable)
        mainHandler.post(evaluateRunnable)
    }

    private fun dispatchIfChanged(): SuppressionDecision {
        val decision = computeDecision()
        if (lastDecision != decision) {
            lastDecision = decision
            onDetachChanged(decision.shouldDetachWindow, decision.reasons)
        }
        return decision
    }

    fun stop() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        OverlaySuppressionBridge.unobserveForegroundPackage(packageObserver)
        OverlaySuppressionBridge.unobserveStateChanges(stateObserver)
        cameraMonitor.stop()
    }
}
