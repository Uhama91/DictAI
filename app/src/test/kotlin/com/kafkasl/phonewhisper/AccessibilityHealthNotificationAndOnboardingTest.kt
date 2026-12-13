package com.kafkasl.phonewhisper

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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

        val controller = Robolectric.buildService(OverlayService::class.java).create()
        try {
            val service = controller.get()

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
            assertTrue((savedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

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
            assertTrue((savedIntentRevoked.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        } finally {
            controller.destroy()
            InjectionGateway.current()?.let { InjectionGateway.unregister(it) }
            ReflectionHelpers.setStaticField(WhisperAccessibilityService::class.java, "connected", null)
            assertFalse(OverlayService.isRunning)
        }
    }

    @Test
    fun `disconnecting and reconnecting accessibility live-updates OverlayService notification without double disconnect count`() {
        val context = RuntimeEnvironment.getApplication()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val shadowApp = Shadows.shadowOf(context)
        val shadowNotifs = Shadows.shadowOf(notificationManager)

        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            context.packageName + "/" + WhisperAccessibilityService::class.java.name
        )

        val overlayController = Robolectric.buildService(OverlayService::class.java).create().startCommand(0, 0)
        val a11yController = Robolectric.buildService(WhisperAccessibilityService::class.java).create()
        try {
            val overlay = overlayController.get()
            val a11y = a11yController.get()
            assertTrue(OverlayService.isRunning)

            shadowApp.clearStartedServices()
            WhisperAccessibilityService::class.java.getDeclaredMethod("onServiceConnected")
                .apply { isAccessible = true }
                .invoke(a11y)

            val connectIntent = shadowApp.nextStartedService
            assertNotNull(connectIntent)
            assertEquals(OverlayService.ACTION_REFRESH_ACCESSIBILITY_STATUS, connectIntent.action)
            overlay.onStartCommand(connectIntent, 0, 1)

            val connectedNotif = shadowNotifs.allNotifications.last()
            assertEquals(
                "Ouvre l'app pour activer le micro",
                connectedNotif.extras.getCharSequence(Notification.EXTRA_TEXT)
            )

            // HyperOS unbinds the accessibility service while setting stays enabled.
            shadowApp.clearStartedServices()
            a11y.onUnbind(Intent())
            assertNull(InjectionGateway.current())
            assertEquals(1, AccessibilityHealthStore(context).disconnectCount)

            val disconnectIntent = shadowApp.nextStartedService
            assertNotNull(disconnectIntent)
            assertEquals(OverlayService.ACTION_REFRESH_ACCESSIBILITY_STATUS, disconnectIntent.action)
            overlay.onStartCommand(disconnectIntent, 0, 2)

            val disconnectedNotif = shadowNotifs.allNotifications.last()
            assertEquals(
                "Insertion déconnectée par Android — touchez pour rétablir",
                disconnectedNotif.extras.getCharSequence(Notification.EXTRA_TEXT)
            )

            // Subsequent onDestroy() after onUnbind() must NOT double-increment disconnectCount.
            a11yController.destroy()
            assertEquals(1, AccessibilityHealthStore(context).disconnectCount)

            // Re-enabling / reconnecting clears the proactive alert back to normal.
            val a11yReconnectController = Robolectric.buildService(WhisperAccessibilityService::class.java).create()
            try {
                shadowApp.clearStartedServices()
                WhisperAccessibilityService::class.java.getDeclaredMethod("onServiceConnected")
                    .apply { isAccessible = true }
                    .invoke(a11yReconnectController.get())

                val reconnectIntent = shadowApp.nextStartedService
                assertNotNull(reconnectIntent)
                assertEquals(OverlayService.ACTION_REFRESH_ACCESSIBILITY_STATUS, reconnectIntent.action)
                overlay.onStartCommand(reconnectIntent, 0, 3)

                val clearedNotif = shadowNotifs.allNotifications.last()
                assertEquals(
                    "Ouvre l'app pour activer le micro",
                    clearedNotif.extras.getCharSequence(Notification.EXTRA_TEXT)
                )

                // Plain non-action start while OverlayService is already running also refreshes notification.
                ReflectionHelpers.setStaticField(WhisperAccessibilityService::class.java, "connected", null)
                InjectionGateway.current()?.let { InjectionGateway.unregister(it) }
                overlay.onStartCommand(Intent(context, OverlayService::class.java), 0, 4)
                val plainRefreshNotif = shadowNotifs.allNotifications.last()
                assertEquals(
                    "Insertion déconnectée par Android — touchez pour rétablir",
                    plainRefreshNotif.extras.getCharSequence(Notification.EXTRA_TEXT)
                )
            } finally {
                a11yReconnectController.destroy()
            }
        } finally {
            overlayController.destroy()
            InjectionGateway.current()?.let { InjectionGateway.unregister(it) }
            ReflectionHelpers.setStaticField(WhisperAccessibilityService::class.java, "connected", null)
            assertFalse(OverlayService.isRunning)
        }
    }

    @Test
    fun `OverlayService executeInsertion updates notification when accessibility gateway is null`() {
        val context = RuntimeEnvironment.getApplication()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val shadowNotifs = Shadows.shadowOf(notificationManager)

        val overlayController = Robolectric.buildService(OverlayService::class.java).create()
        try {
            val overlay = overlayController.get()
            Settings.Secure.putString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                context.packageName + "/" + WhisperAccessibilityService::class.java.name
            )
            ReflectionHelpers.setStaticField(WhisperAccessibilityService::class.java, "connected", null)
            InjectionGateway.current()?.let { InjectionGateway.unregister(it) }
            AccessibilityHealthStore(context).markConnected()

            val executeInsertion = OverlayService::class.java.getDeclaredMethod(
                "executeInsertion",
                String::class.java,
                Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }

            val result = executeInsertion.invoke(overlay, "dictée test", false) as InjectionResult
            assertEquals(InjectionResult.Copied, result)

            val notif = shadowNotifs.allNotifications.last()
            assertEquals(
                "Insertion déconnectée par Android — touchez pour rétablir",
                notif.extras.getCharSequence(Notification.EXTRA_TEXT)
            )
        } finally {
            overlayController.destroy()
            InjectionGateway.current()?.let { InjectionGateway.unregister(it) }
            ReflectionHelpers.setStaticField(WhisperAccessibilityService::class.java, "connected", null)
        }
    }

    @Test
    fun `OnboardingActivity displays Xiaomi steps when Xiaomi manufacturer and hides them when Non-Xiaomi`() {
        val originalManufacturer = Build.MANUFACTURER
        val originalBrand = Build.BRAND
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Xiaomi")
            ReflectionHelpers.setStaticField(Build::class.java, "BRAND", "Xiaomi")

            val xiaomiController = Robolectric.buildActivity(OnboardingActivity::class.java).create().start().resume()
            try {
                val root = xiaomiController.get().findViewById<ViewGroup>(android.R.id.content)
                views(root).filterIsInstance<TextView>()
                    .single { it.text == "Batterie et notifications · conseillé" }
                    .performClick()

                val xiaomiTitles = views(root).filterIsInstance<TextView>().map { it.text.toString() }
                assertTrue(xiaomiTitles.contains("1. Autoriser les paramètres restreints"))
                assertTrue(xiaomiTitles.contains("2. Désactiver l'interruption d'activité"))
                assertTrue(xiaomiTitles.contains("3. Batterie sans restriction"))
                assertTrue(xiaomiTitles.contains("4. Démarrage automatique + verrouillage"))
            } finally {
                xiaomiController.pause().stop().destroy()
            }

            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Google")
            ReflectionHelpers.setStaticField(Build::class.java, "BRAND", "Google")

            val googleController = Robolectric.buildActivity(OnboardingActivity::class.java).create().start().resume()
            try {
                val root = googleController.get().findViewById<ViewGroup>(android.R.id.content)
                views(root).filterIsInstance<TextView>()
                    .single { it.text == "Batterie et notifications · conseillé" }
                    .performClick()

                val googleTitles = views(root).filterIsInstance<TextView>().map { it.text.toString() }
                assertFalse(googleTitles.contains("1. Autoriser les paramètres restreints"))
                assertFalse(googleTitles.contains("2. Désactiver l'interruption d'activité"))
                assertFalse(googleTitles.contains("3. Batterie sans restriction"))
                assertFalse(googleTitles.contains("4. Démarrage automatique + verrouillage"))
                assertTrue(googleTitles.contains("Batterie sans restriction"))
            } finally {
                googleController.pause().stop().destroy()
            }
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", originalManufacturer)
            ReflectionHelpers.setStaticField(Build::class.java, "BRAND", originalBrand)
        }
    }

    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
}
