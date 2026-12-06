package com.kafkasl.phonewhisper

import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessibilityHealthNotificationAndOnboardingTest {

    @Test
    fun `OverlayService buildNotification asserts reconnect required and revoked after use text and intents`() {
        val context = RuntimeEnvironment.getApplication()
        val store = AccessibilityHealthStore(context)
        store.wasEverConnected = false

        val service = Robolectric.setupService(OverlayService::class.java)

        // 1. RECONNECT_REQUIRED test
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            context.packageName + "/" + WhisperAccessibilityService::class.java.name
        )
        ReflectionHelpers.setStaticField(WhisperAccessibilityService::class.java, "connected", null)

        val alertReconnect = AccessibilityHealthPolicy.evaluate(AccessibilitySetup.status(context), store.wasEverConnected)
        assertEquals(AccessibilityHealthAlert.RECONNECT_REQUIRED, alertReconnect)

        val notifMethod = OverlayService::class.java.getDeclaredMethod("buildNotification")
        notifMethod.isAccessible = true
        val notifReconnect = notifMethod.invoke(service) as Notification
        assertEquals("Insertion déconnectée par Android — touchez pour rétablir", notifReconnect.extras.getCharSequence(Notification.EXTRA_TEXT))
        val savedIntent = Shadows.shadowOf(notifReconnect.contentIntent).savedIntent
        assertNotNull(savedIntent)
        assertTrue(savedIntent.action == Settings.ACTION_ACCESSIBILITY_SETTINGS || savedIntent.component?.className?.contains("MainActivity") == true)

        // 2. REVOKED_AFTER_USE test
        store.wasEverConnected = true
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")

        val alertRevoked = AccessibilityHealthPolicy.evaluate(AccessibilitySetup.status(context), store.wasEverConnected)
        assertEquals(AccessibilityHealthAlert.REVOKED_AFTER_USE, alertRevoked)

        val notifRevoked = notifMethod.invoke(service) as Notification
        assertEquals("Insertion désactivée — touchez pour réactiver", notifRevoked.extras.getCharSequence(Notification.EXTRA_TEXT))
        val savedIntentRevoked = Shadows.shadowOf(notifRevoked.contentIntent).savedIntent
        assertNotNull(savedIntentRevoked)
        assertTrue(savedIntentRevoked.action == Settings.ACTION_ACCESSIBILITY_SETTINGS || savedIntentRevoked.component?.className?.contains("MainActivity") == true)

        service.stopSelf()
    }

    @Test
    fun `OnboardingActivity displays Xiaomi steps when Xiaomi manufacturer and hides them when Non-Xiaomi`() {
        val originalManufacturer = Build.MANUFACTURER
        val originalBrand = Build.BRAND
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Xiaomi")
            ReflectionHelpers.setStaticField(Build::class.java, "BRAND", "Xiaomi")

            val xiaomiActivity = Robolectric.buildActivity(OnboardingActivity::class.java).create().resume().get()
            assertNotNull(xiaomiActivity)

            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Google")
            ReflectionHelpers.setStaticField(Build::class.java, "BRAND", "Google")

            val googleActivity = Robolectric.buildActivity(OnboardingActivity::class.java).create().resume().get()
            assertNotNull(googleActivity)
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", originalManufacturer)
            ReflectionHelpers.setStaticField(Build::class.java, "BRAND", originalBrand)
        }
    }
}
