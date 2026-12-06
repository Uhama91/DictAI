package com.kafkasl.phonewhisper

import android.content.Intent
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class OverlayControlsTest {

    @Test
    fun testOverlaySuppressionPolicyAndPrefs() {
        val state = OverlaySuppressionState(
            manualHidden = false,
            autoHideOnPermissionDialogs = true,
            autoHideOnCamera = true,
            activeForegroundPackage = "com.google.android.permissioncontroller",
            ownPackageName = "com.uhama.whisperpin",
            cameraInUseByOtherApp = false,
            excludedPackages = emptySet()
        )
        val decision = OverlaySuppressionPolicy.evaluate(state)
        assertTrue(decision.shouldDetachWindow)
        assertTrue(decision.reasons.contains(SuppressionReason.SYSTEM_PERMISSION_DIALOG))
    }

    @Test
    fun testExcludedAppsActivityRenders() {
        ActivityScenario.launch(OverlayExcludedAppsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity)
            }
        }
    }
}
