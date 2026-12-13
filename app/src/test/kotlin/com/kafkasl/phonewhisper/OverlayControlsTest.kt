package com.kafkasl.phonewhisper

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.hardware.camera2.CameraManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "fr-rFR-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayControlsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        clearState()
    }

    @After
    fun tearDown() {
        clearState()
    }

    private fun clearState() {
        OverlaySuppressionBridge.resetForTests()
        listOf("dictai_overlay_suppression", "dictation_draft", "phonewhisper", "note_capture", "whisperpin")
            .forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        ThemeModeController.apply(context, ThemeMode.SYSTEM)
        NoteImageStore(context).pending()?.let { pending ->
            runCatching { NoteImageStore(context).clearPending(pending.id) }
        }
        ShadowSettings.reset()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `OverlayService detaches via WindowManager on manual hide and excluded app, preserves draft, and updates notification`() {
        ShadowSettings.setCanDrawOverlays(true)
        DictationDraftStore(context).save("Brouillon dicté important")

        val controller = Robolectric.buildService(OverlayService::class.java)
        val service = controller.create().get()
        try {
            val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val shadowWm = Shadow.extract<ShadowWindowManagerImpl>(wm)
            val container = field<View>(service, "container")
            val livePanel = field<View>(service, "livePanel")
            val liveText = field<EditText>(service, "liveText")

            assertTrue(field<Boolean>(service, "pillAttached"))
            assertTrue(field<Boolean>(service, "livePanelAdded"))
            assertTrue(field<Boolean>(service, "livePreviewVisible"))
            assertTrue(container in shadowWm.views)
            assertTrue(livePanel in shadowWm.views)
            assertEquals("Brouillon dicté important", liveText.text.toString())

            val initialNotif = currentServiceNotification(service)
            val initialAction = initialNotif.actions.single()
            assertEquals("Masquer la pastille", initialAction.title.toString())
            val actionIntent = Shadows.shadowOf(initialAction.actionIntent).savedIntent
            assertEquals(OverlayService.ACTION_TOGGLE_MANUAL_HIDE, actionIntent.action)

            // 1) Toggle manual hide via notification action intent
            service.onStartCommand(
                Intent(context, OverlayService::class.java).setAction(OverlayService.ACTION_TOGGLE_MANUAL_HIDE),
                0,
                1,
            )
            assertTrue(OverlaySuppressionPrefs(context).manualHidden)
            assertFalse(field<Boolean>(service, "pillAttached"))
            assertFalse(field<Boolean>(service, "livePanelAdded"))
            assertFalse(container in shadowWm.views)
            assertFalse(livePanel in shadowWm.views)
            // Draft and panel visibility preference remain intact
            assertTrue(field<Boolean>(service, "livePreviewVisible"))
            assertEquals("Brouillon dicté important", liveText.text.toString())

            val hiddenNotif = currentServiceNotification(service)
            assertEquals(
                "Pastille masquée · appuyez pour réafficher",
                hiddenNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
            assertEquals("Afficher la pastille", hiddenNotif.actions.single().title.toString())

            // 2) Toggle manual hide back to visible -> idempotent re-attach
            service.onStartCommand(
                Intent(context, OverlayService::class.java).setAction(OverlayService.ACTION_TOGGLE_MANUAL_HIDE),
                0,
                2,
            )
            assertFalse(OverlaySuppressionPrefs(context).manualHidden)
            assertTrue(field<Boolean>(service, "pillAttached"))
            assertTrue(field<Boolean>(service, "livePanelAdded"))
            assertTrue(container in shadowWm.views)
            assertTrue(livePanel in shadowWm.views)
            assertEquals(
                "Masquer la pastille",
                currentServiceNotification(service).actions.single().title.toString(),
            )

            // 3) Excluded foreground app triggers real detachment, non-excluded restores without duplicates
            OverlaySuppressionBridge.onForegroundPackage("com.miui.camera")
            ShadowLooper.idleMainLooper()
            assertFalse(field<Boolean>(service, "pillAttached"))
            assertFalse(container in shadowWm.views)
            assertFalse(livePanel in shadowWm.views)
            assertEquals(
                "Pastille masquée · appuyez pour réafficher",
                currentServiceNotification(service).extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )

            // Guarded operations while suppressed must neither re-attach nor crash
            service.onConfigurationChanged(context.resources.configuration)
            service.onStartCommand(
                Intent(context, OverlayService::class.java).setAction(OverlayService.ACTION_ARM_MIC),
                0,
                3,
            )
            assertFalse(field<Boolean>(service, "pillAttached"))
            assertFalse(field<Boolean>(service, "livePanelAdded"))
            assertFalse(container in shadowWm.views)
            assertFalse(livePanel in shadowWm.views)

            val viewsBeforeRestore = shadowWm.views.size
            OverlaySuppressionBridge.onForegroundPackage("com.whatsapp")
            ShadowLooper.idleMainLooper()
            assertTrue(field<Boolean>(service, "pillAttached"))
            assertTrue(field<Boolean>(service, "livePanelAdded"))
            assertEquals(viewsBeforeRestore + 2, shadowWm.views.size)
            assertEquals("Brouillon dicté important", liveText.text.toString())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `OverlayService cold-starts suppressed without attaching windows and destroys cleanly`() {
        ShadowSettings.setCanDrawOverlays(true)
        OverlaySuppressionPrefs(context).manualHidden = true
        DictationDraftStore(context).save("Brouillon silencieux")

        val controller = Robolectric.buildService(OverlayService::class.java)
        val service = controller.create().get()
        try {
            val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val shadowWm = Shadow.extract<ShadowWindowManagerImpl>(wm)
            val container = field<View>(service, "container")
            val livePanel = field<View>(service, "livePanel")

            assertFalse(field<Boolean>(service, "pillAttached"))
            assertFalse(field<Boolean>(service, "livePanelAdded"))
            assertFalse(container in shadowWm.views)
            assertFalse(livePanel in shadowWm.views)
            assertTrue(field<Boolean>(service, "livePreviewVisible"))

            val notif = currentServiceNotification(service)
            assertEquals(
                "Pastille masquée · appuyez pour réafficher",
                notif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
            assertEquals("Afficher la pastille", notif.actions.single().title.toString())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `OverlayQuickTileService avoids starting OverlayService when toggling hidden while not running`() {
        ShadowSettings.setCanDrawOverlays(true)
        assertFalse(OverlayService.isRunning)

        val tileController = Robolectric.buildService(OverlayQuickTileService::class.java)
        val tileService = tileController.create().get()
        val appShadow = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        appShadow.clearStartedServices()

        // First click: visible -> hidden while OverlayService is NOT running -> must NOT start FGS
        tileService.onClick()
        assertTrue(OverlaySuppressionPrefs(context).manualHidden)
        assertNull(appShadow.peekNextStartedService())

        // Second click: hidden -> visible with overlay permission -> starts OverlayService with refresh action
        tileService.onClick()
        assertFalse(OverlaySuppressionPrefs(context).manualHidden)
        val started = appShadow.nextStartedService
        assertNotNull(started)
        assertEquals(OverlayService.ACTION_REFRESH_SUPPRESSION, started.action)

        // Third click while OverlayService IS running: visible -> hidden DOES notify OverlayService
        val overlayController = Robolectric.buildService(OverlayService::class.java)
        overlayController.create().get()
        try {
            appShadow.clearStartedServices()
            tileService.onClick()
            assertTrue(OverlaySuppressionPrefs(context).manualHidden)
            val refreshIntent = appShadow.nextStartedService
            assertNotNull(refreshIntent)
            assertEquals(OverlayService.ACTION_REFRESH_SUPPRESSION, refreshIntent.action)
        } finally {
            overlayController.destroy()
        }
    }

    @Test
    fun `OverlaySuppressionController honors NoteCameraActivity isActive and stops cleanly`() {
        val pending = NoteImageStore(context).beginBatch(NoteImageKind.CAMERA, resume = false, number = 1, maxImages = 3)
        val events = mutableListOf<Pair<Boolean, Set<SuppressionReason>>>()
        val suppressionController = OverlaySuppressionController(context) { shouldDetach, reasons ->
            events += shouldDetach to reasons
        }

        val cameraController = Robolectric.buildActivity(
            NoteCameraActivity::class.java,
            Intent(context, NoteCameraActivity::class.java).putExtra("captureId", pending.id),
        ).create().start()

        try {
            assertTrue(NoteCameraActivity.isActive)

            val cameraMonitor = field<CameraActivityMonitor>(suppressionController, "cameraMonitor")
            val availabilityCallback = field<CameraManager.AvailabilityCallback>(cameraMonitor, "callback")
            availabilityCallback.onCameraUnavailable("0")
            ShadowLooper.idleMainLooper()

            assertFalse(
                "DictAI's own NoteCameraActivity must NOT trigger CAMERA_IN_USE detachment",
                suppressionController.currentDecision().shouldDetachWindow,
            )

            // When NoteCameraActivity stops while hardware camera is still busy, CAMERA_IN_USE activates
            cameraController.stop()
            ShadowLooper.idleMainLooper()
            assertFalse(NoteCameraActivity.isActive)
            val decisionAfterStop = suppressionController.currentDecision()
            assertTrue(decisionAfterStop.shouldDetachWindow)
            assertTrue(SuppressionReason.CAMERA_IN_USE in decisionAfterStop.reasons)

            // After controller.stop(), no further callbacks may fire
            suppressionController.stop()
            val countBeforeStoppedEvents = events.size
            availabilityCallback.onCameraAvailable("0")
            OverlaySuppressionBridge.onForegroundPackage("com.miui.camera")
            OverlaySuppressionBridge.notifyPrefsChanged()
            ShadowLooper.idleMainLooper()
            assertEquals(countBeforeStoppedEvents, events.size)
        } finally {
            runCatching { cameraController.destroy() }
            suppressionController.stop()
        }
    }

    @Test
    fun `OverlayExcludedAppsActivity renders dark mode, deduplicates launchers, filters live, and persists switches`() {
        PersistencePrefs(context).themeMode = ThemeMode.DARK
        ThemeModeController.apply(context, ThemeMode.DARK)
        registerLauncherApp("com.example.cam", "Appareil Pro", "CamMainActivity")
        registerLauncherApp("com.example.cam", "Appareil Pro Alias", "CamAliasActivity")
        registerLauncherApp("com.example.notes", "Bloc-Notes", "NotesMainActivity")
        // Verify MainActivity (own package) is present in launcher query and excluded by the activity
        val ownQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        assertTrue(
            context.packageManager.queryIntentActivities(ownQuery, 0)
                .any { it.activityInfo.packageName == context.packageName },
        )

        val activityController = Robolectric.buildActivity(OverlayExcludedAppsActivity::class.java).setup()
        try {
            val activity = activityController.get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val allViews = descendants(root)

            val backView = allViews.filterIsInstance<TextView>().firstOrNull { it.text.toString() == "‹ Retour" }
            assertNotNull("Expected back button", backView)

            val titleView = allViews.filterIsInstance<TextView>().firstOrNull {
                it.text.toString().contains("Masquage")
            }
            assertNotNull(titleView)
            assertEquals(ThemeTokens.DARK.ink, titleView!!.currentTextColor)

            val searchField = allViews.filterIsInstance<EditText>().firstOrNull {
                it.hint?.toString() == "Rechercher une application…"
            }
            assertNotNull("Expected search EditText", searchField)

            val recycler = allViews.filterIsInstance<RecyclerView>().first()
            assertFalse(recycler.clipToPadding)
            assertTrue(recycler.paddingBottom >= 48)
            // Own package excluded, duplicate launcher deduplicated -> 2 unique third-party apps
            assertEquals(2, recycler.adapter?.itemCount)

            // Switches toggle and persist preferences
            val switches = allViews.filterIsInstance<MaterialSwitch>()
            val switchManual = switches.first { it.text.toString().contains("Masquer la pastille maintenant") }
            val switchCamera = switches.first { it.text.toString().contains("caméra") }
            assertEquals(ThemeTokens.DARK.ink, switchManual.currentTextColor)

            switchManual.isChecked = true
            switchCamera.isChecked = false
            assertTrue(OverlaySuppressionPrefs(context).manualHidden)
            assertFalse(OverlaySuppressionPrefs(context).autoHideOnCamera)

            // Live filter narrows RecyclerView results by name or package
            searchField!!.setText("notes")
            assertEquals(1, recycler.adapter?.itemCount)
            searchField.setText("com.example.cam")
            assertEquals(1, recycler.adapter?.itemCount)
            searchField.setText("")
            assertEquals(2, recycler.adapter?.itemCount)

            // Syncs switch state in onResume when prefs changed externally
            OverlaySuppressionPrefs(context).manualHidden = false
            activityController.pause().resume()
            assertFalse(switchManual.isChecked)

            // Toggle excluded app directly via adapter row switch
            recycler.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            recycler.layout(0, 0, 1080, 1920)
            val notesSwitch = descendants(recycler).filterIsInstance<MaterialSwitch>()
                .first { it.contentDescription?.toString()?.contains("Bloc-Notes") == true }
            notesSwitch.performClick()
            assertTrue("com.example.notes" in OverlaySuppressionPrefs(context).excludedPackages)
        } finally {
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `WhisperAccessibilityService ignores IME and SystemUI windows and clears bridge on unbind`() {
        val controller = Robolectric.buildService(WhisperAccessibilityService::class.java)
        val service = controller.create().get()
        try {
            service.onAccessibilityEvent(windowStateEvent("com.miui.camera"))
            assertEquals("com.miui.camera", OverlaySuppressionBridge.currentForegroundPackage())

            // Gboard / IME & SystemUI must NOT overwrite excluded foreground app
            service.onAccessibilityEvent(windowStateEvent("com.google.android.inputmethod.latin"))
            assertEquals("com.miui.camera", OverlaySuppressionBridge.currentForegroundPackage())

            service.onAccessibilityEvent(windowStateEvent("com.android.systemui"))
            assertEquals("com.miui.camera", OverlaySuppressionBridge.currentForegroundPackage())

            // Verify TYPE_INPUT_METHOD window type is also ignored regardless of package name
            val imeWindow = AccessibilityWindowInfo.obtain().apply {
                Shadows.shadowOf(this).setId(77)
                Shadows.shadowOf(this).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            }
            Shadows.shadowOf(service).setWindows(listOf(imeWindow))
            service.onAccessibilityEvent(windowStateEvent("com.touchtype.swiftkey", windowId = 77))
            assertEquals("com.miui.camera", OverlaySuppressionBridge.currentForegroundPackage())

            service.onUnbind(Intent())
            assertNull(OverlaySuppressionBridge.currentForegroundPackage())
        } finally {
            controller.destroy()
        }
    }

    private fun currentServiceNotification(service: OverlayService): Notification {
        val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return Shadows.shadowOf(nm).getNotification(1001)
            ?: Shadows.shadowOf(service).lastForegroundNotification
    }

    private fun registerLauncherApp(pkg: String, label: String, activityName: String) {
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            name = label
            nonLocalizedLabel = label
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkg
            applicationInfo = appInfo
        }
        shadowPm.installPackage(pkgInfo)
        val component = ComponentName(pkg, "$pkg.$activityName")
        val activityInfo = ActivityInfo().apply {
            packageName = pkg
            name = component.className
            this.applicationInfo = appInfo
            nonLocalizedLabel = label
        }
        shadowPm.addOrUpdateActivity(activityInfo)
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        shadowPm.addIntentFilterForActivity(component, filter)
    }

    private fun windowStateEvent(pkg: String, windowId: Int = 1): AccessibilityEvent =
        AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = pkg
            runCatching {
                AccessibilityEvent::class.java.getMethod("setWindowId", Int::class.javaPrimitiveType)
                    .invoke(this, windowId)
            }
        }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun <T> field(target: Any, name: String): T = target.javaClass.getDeclaredField(name).run {
        isAccessible = true
        @Suppress("UNCHECKED_CAST")
        get(target) as T
    }
}
