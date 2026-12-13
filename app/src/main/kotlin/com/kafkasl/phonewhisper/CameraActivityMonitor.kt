package com.kafkasl.phonewhisper

import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper

internal class CameraActivityMonitor(
    context: Context,
    private val onExternalCameraActiveChanged: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val busyCameraIds = mutableSetOf<String>()
    @Volatile private var stopped = false
    private var cameraManager: CameraManager? = null
    private var callback: CameraManager.AvailabilityCallback? = null

    init {
        runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (cm != null) {
                cameraManager = cm
                val cb = object : CameraManager.AvailabilityCallback() {
                    override fun onCameraUnavailable(cameraId: String) {
                        if (stopped) return
                        busyCameraIds.add(cameraId)
                        notifyState()
                    }

                    override fun onCameraAvailable(cameraId: String) {
                        if (stopped) return
                        busyCameraIds.remove(cameraId)
                        notifyState()
                    }
                }
                callback = cb
                cm.registerAvailabilityCallback(cb, mainHandler)
            }
        }
    }

    private fun notifyState() {
        if (stopped) return
        onExternalCameraActiveChanged(busyCameraIds.isNotEmpty())
    }

    fun stop() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        runCatching {
            val cm = cameraManager
            val cb = callback
            if (cm != null && cb != null) {
                cm.unregisterAvailabilityCallback(cb)
            }
        }
        cameraManager = null
        callback = null
        busyCameraIds.clear()
    }
}
