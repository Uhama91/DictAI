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
    private var cameraActive = false
    private var lastDecision: SuppressionDecision? = null

    private val cameraMonitor = CameraActivityMonitor(context) { active ->
        cameraActive = active
        evaluateAndDispatch()
    }

    private val packageObserver: (String?) -> Unit = { pkg ->
        evaluateAndDispatch()
    }

    private val stateObserver: () -> Unit = {
        evaluateAndDispatch()
    }

    init {
        OverlaySuppressionBridge.observeForegroundPackage(packageObserver)
        OverlaySuppressionBridge.observeStateChanges(stateObserver)
        // Initial evaluation
        evaluateAndDispatch()
    }

    fun evaluateAndDispatch() {
        mainHandler.post {
            val state = OverlaySuppressionState(
                manualHidden = prefs.manualHidden,
                autoHideOnPermissionDialogs = prefs.autoHideOnPermissionDialogs,
                autoHideOnCamera = prefs.autoHideOnCamera,
                activeForegroundPackage = OverlaySuppressionBridge.currentForegroundPackage(),
                ownPackageName = context.packageName,
                cameraInUseByOtherApp = cameraActive,
                ownCameraActive = false,
                excludedPackages = prefs.excludedPackages
            )
            val decision = OverlaySuppressionPolicy.evaluate(state)
            if (lastDecision != decision) {
                lastDecision = decision
                onDetachChanged(decision.shouldDetachWindow, decision.reasons)
            }
        }
    }

    fun stop() {
        OverlaySuppressionBridge.unobserveForegroundPackage(packageObserver)
        OverlaySuppressionBridge.unobserveStateChanges(stateObserver)
        cameraMonitor.stop()
    }
}
