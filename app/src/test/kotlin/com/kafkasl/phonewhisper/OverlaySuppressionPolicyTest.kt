package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlaySuppressionPolicyTest {

    @Test fun `default idle state keeps pill attached`() {
        val decision = OverlaySuppressionPolicy.evaluate(
            OverlaySuppressionState(
                activeForegroundPackage = "com.whatsapp",
                excludedPackages = OverlaySuppressionPolicy.DEFAULT_EXCLUDED_PACKAGES,
            )
        )
        assertFalse(decision.shouldDetachWindow)
        assertTrue(decision.reasons.isEmpty())
    }

    @Test fun `system permission dialogs always detach the overlay window`() {
        for (pkg in listOf(
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.lbe.security.miui",
        )) {
            val decision = OverlaySuppressionPolicy.evaluate(
                OverlaySuppressionState(activeForegroundPackage = pkg)
            )
            assertTrue("Expected detachment for $pkg", decision.shouldDetachWindow)
            assertTrue(SuppressionReason.SYSTEM_PERMISSION_DIALOG in decision.reasons)
        }
    }

    @Test fun `external camera usage detaches overlay unless DictAI own camera is active`() {
        val otherAppCamera = OverlaySuppressionPolicy.evaluate(
            OverlaySuppressionState(cameraInUseByOtherApp = true, ownCameraActive = false)
        )
        assertTrue(otherAppCamera.shouldDetachWindow)
        assertTrue(SuppressionReason.CAMERA_IN_USE in otherAppCamera.reasons)

        val ownCamera = OverlaySuppressionPolicy.evaluate(
            OverlaySuppressionState(cameraInUseByOtherApp = true, ownCameraActive = true)
        )
        assertFalse(ownCamera.shouldDetachWindow)
    }

    @Test fun `excluded video broadcast app detaches overlay and restores on app switch`() {
        val excluded = setOf("com.example.livevideo", "com.miui.camera")
        val inVideoApp = OverlaySuppressionPolicy.evaluate(
            OverlaySuppressionState(
                activeForegroundPackage = "com.example.livevideo",
                excludedPackages = excluded,
            )
        )
        assertTrue(inVideoApp.shouldDetachWindow)
        assertEquals(setOf(SuppressionReason.EXCLUDED_APP), inVideoApp.reasons)

        val backToNotes = OverlaySuppressionPolicy.evaluate(
            OverlaySuppressionState(
                activeForegroundPackage = "com.google.android.keep",
                excludedPackages = excluded,
            )
        )
        assertFalse(backToNotes.shouldDetachWindow)
    }

    @Test fun `manual hide detaches even over DictAI itself`() {
        val decision = OverlaySuppressionPolicy.evaluate(
            OverlaySuppressionState(
                manualHidden = true,
                activeForegroundPackage = "com.uhama.whisperpin",
            )
        )
        assertTrue(decision.shouldDetachWindow)
        assertTrue(SuppressionReason.MANUAL_HIDDEN in decision.reasons)
    }

    @Test fun `prefs initialize defaults once and remember user removal`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = OverlaySuppressionPrefs(context)
        assertTrue(prefs.autoHideOnCamera)
        assertTrue(prefs.autoHideOnPermissionDialogs)
        assertTrue(prefs.excludedPackages.contains("com.miui.camera"))

        prefs.setExcluded("com.miui.camera", false)
        prefs.setExcluded("com.example.broadcast", true)

        val reloaded = OverlaySuppressionPrefs(context)
        assertFalse(reloaded.excludedPackages.contains("com.miui.camera"))
        assertTrue(reloaded.excludedPackages.contains("com.example.broadcast"))
    }

    @Test fun `bridge notifies listeners only on effective state transitions`() {
        val events = mutableListOf<String?>()
        val listener: (String?) -> Unit = { events += it }
        OverlaySuppressionBridge.resetForTests()
        OverlaySuppressionBridge.observeForegroundPackage(listener)
        try {
            OverlaySuppressionBridge.onForegroundPackage("com.miui.camera")
            OverlaySuppressionBridge.onForegroundPackage("com.miui.camera")
            OverlaySuppressionBridge.onForegroundPackage("com.whatsapp")
            assertEquals(listOf("com.miui.camera", "com.whatsapp"), events)
        } finally {
            OverlaySuppressionBridge.unobserveForegroundPackage(listener)
        }
    }
}
