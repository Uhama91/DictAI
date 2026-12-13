package com.kafkasl.phonewhisper

internal enum class SuppressionReason {
    MANUAL_HIDDEN,
    SYSTEM_PERMISSION_DIALOG,
    CAMERA_IN_USE,
    EXCLUDED_APP
}

internal data class OverlaySuppressionState(
    val manualHidden: Boolean = false,
    val autoHideOnPermissionDialogs: Boolean = true,
    val autoHideOnCamera: Boolean = true,
    val activeForegroundPackage: String? = null,
    val ownPackageName: String = "com.uhama.whisperpin",
    val cameraInUseByOtherApp: Boolean = false,
    val ownCameraActive: Boolean = false,
    val excludedPackages: Set<String> = emptySet()
)

internal data class SuppressionDecision(
    val shouldDetachWindow: Boolean,
    val reasons: Set<SuppressionReason>
)

internal object OverlaySuppressionPolicy {

    val SYSTEM_PERMISSION_PACKAGES = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.lbe.security.miui",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller"
    )

    val DEFAULT_EXCLUDED_PACKAGES = setOf(
        "com.android.camera",
        "com.miui.camera",
        "com.google.android.GoogleCamera",
        "tv.twitch.android.app",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.streamlabs",
        "com.prism.live",
        "us.zoom.videomeetings",
        "com.google.android.apps.tachyon",
        "com.discord",
        "com.instagram.android",
        "com.snapchat.android",
        "com.google.android.apps.youtube.creator"
    )

    fun evaluate(state: OverlaySuppressionState): SuppressionDecision {
        val reasons = mutableSetOf<SuppressionReason>()

        if (state.manualHidden) {
            reasons.add(SuppressionReason.MANUAL_HIDDEN)
        }

        if (state.autoHideOnPermissionDialogs) {
            val pkg = state.activeForegroundPackage
            if (pkg != null && SYSTEM_PERMISSION_PACKAGES.contains(pkg)) {
                reasons.add(SuppressionReason.SYSTEM_PERMISSION_DIALOG)
            }
        }

        if (state.autoHideOnCamera) {
            if (state.cameraInUseByOtherApp && !state.ownCameraActive) {
                reasons.add(SuppressionReason.CAMERA_IN_USE)
            }
        }

        val currentPkg = state.activeForegroundPackage
        if (currentPkg != null && currentPkg != state.ownPackageName) {
            if (state.excludedPackages.contains(currentPkg)) {
                reasons.add(SuppressionReason.EXCLUDED_APP)
            }
        }

        return SuppressionDecision(
            shouldDetachWindow = reasons.isNotEmpty(),
            reasons = reasons
        )
    }
}
