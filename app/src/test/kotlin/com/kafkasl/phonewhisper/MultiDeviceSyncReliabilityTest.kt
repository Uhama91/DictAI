package com.kafkasl.phonewhisper

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiDeviceSyncReliabilityTest {
    private lateinit var tablet: Context
    private val account = "user-sync-rel"
    private val phoneActor = "00000000-0000-0000-0000-000000000011"

    @Before fun setUp() {
        tablet = IsolatedDeviceContext(RuntimeEnvironment.getApplication(), "tablet-${UUID.randomUUID()}")
    }

    @Test fun `remote replica with newer formatting_engine future enum and future pref still merges vocabulary without data_error`() {
        val store = PreferenceSyncStore(tablet, account)
        val remote = SyncDocument(emptyMap()).record(
            mapOf(
                "pref:formatting_engine" to "neural_v9",
                "pref:cloud_cleanup_model" to "lfm3-future-model",
                "pref:future_postprocess_flag" to "enabled",
                "pref:dictation_language" to "en",
                SyncVocabulary.entries("poco => Poco F7").keys.single() to "poco => Poco F7",
            ),
            phoneActor,
        )

        val merged = store.mergeRemote(listOf(remote))

        // Known preferences and vocabulary MUST still converge cleanly on the tablet.
        val prefs = tablet.getSharedPreferences("whisperpin", Context.MODE_PRIVATE)
        assertEquals("en", prefs.getString("dictation_language", null))
        assertEquals("poco => Poco F7", prefs.getString("vocab_raw", null))
        // Forward-compatible remote entries MUST be preserved in the CRDT so the tablet does not wipe them.
        assertEquals("enabled", merged.liveValues()["pref:future_postprocess_flag"])
        assertEquals("neural_v9", merged.liveValues()["pref:formatting_engine"])
        assertEquals("lfm3-future-model", merged.liveValues()["pref:cloud_cleanup_model"])

        val captured = store.captureLocal()
        assertEquals("lfm3-future-model", captured.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("neural_v9", captured.liveValues()["pref:formatting_engine"])
        assertEquals("enabled", captured.liveValues()["pref:future_postprocess_flag"])
    }

    @Test fun `sync 1 followed by sync 2 with preserved forward-compat prefs never fails with data_error`() {
        val store = PreferenceSyncStore(tablet, account)
        val sync1Remote = SyncDocument(emptyMap()).record(
            mapOf(
                "pref:future_flag" to "enabled",
                "pref:cloud_cleanup_model" to "lfm3-future-model",
                "pref:formatting_engine" to "neural_v9",
                "pref:dictation_language" to "fr",
            ),
            phoneActor,
        )

        // Sync #1
        val preview1 = store.previewRemote(listOf(sync1Remote))
        assertEquals("enabled", preview1.liveValues()["pref:future_flag"])
        val merged1 = store.mergeRemote(listOf(sync1Remote))
        assertEquals("enabled", merged1.liveValues()["pref:future_flag"])
        assertEquals("lfm3-future-model", merged1.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("neural_v9", merged1.liveValues()["pref:formatting_engine"])

        // Sync #2 (remote adds a new vocabulary item while keeping the forward-compat prefs)
        val sync2Remote = sync1Remote.record(
            sync1Remote.liveValues() + (SyncVocabulary.entries("pad7 => Pad 7").keys.single() to "pad7 => Pad 7"),
            phoneActor,
        )
        val preview2 = store.previewRemote(listOf(sync2Remote))
        assertEquals("enabled", preview2.liveValues()["pref:future_flag"])
        val merged2 = store.mergeRemote(listOf(sync2Remote))
        assertEquals("pad7 => Pad 7", tablet.getSharedPreferences("whisperpin", Context.MODE_PRIVATE).getString("vocab_raw", null))
        assertEquals("enabled", merged2.liveValues()["pref:future_flag"])
        assertEquals("lfm3-future-model", merged2.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("neural_v9", merged2.liveValues()["pref:formatting_engine"])

        val captured2 = store.captureLocal()
        assertEquals("enabled", captured2.liveValues()["pref:future_flag"])
        assertEquals("lfm3-future-model", captured2.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("neural_v9", captured2.liveValues()["pref:formatting_engine"])
    }

    @Test fun `unsupported remote cloud_cleanup_model leaves local setting untouched and local edit overrides cleanly`() {
        val prefs = tablet.getSharedPreferences("whisperpin", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("cloud_cleanup_model", "gpt-5-4-nano")
            .putString("formatting_engine", "cloud")
            .putBoolean("cloud_cleanup_enabled", true)
            .commit()

        val store = PreferenceSyncStore(tablet, account)
        val initialLocal = store.captureLocal()
        val remote = initialLocal.record(
            mapOf(
                "pref:cloud_cleanup_model" to "lfm3-future-model",
                "pref:formatting_engine" to "neural_v9",
            ),
            phoneActor,
        )

        val merged = store.mergeRemote(listOf(remote))
        // Local SharedPreferences must NOT be clobbered by unsupported remote enums.
        assertEquals("gpt-5-4-nano", prefs.getString("cloud_cleanup_model", null))
        assertEquals("cloud", prefs.getString("formatting_engine", null))
        // CRDT preserves remote values while local remains unchanged.
        assertEquals("lfm3-future-model", merged.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("neural_v9", merged.liveValues()["pref:formatting_engine"])
        assertEquals("lfm3-future-model", store.captureLocal().liveValues()["pref:cloud_cleanup_model"])
        assertEquals("neural_v9", store.captureLocal().liveValues()["pref:formatting_engine"])

        // Once Pad 7 user explicitly edits local settings, captureLocal must emit the new local choices.
        prefs.edit()
            .putString("cloud_cleanup_model", "mistral-small-3-2")
            .putString("formatting_engine", "off")
            .putBoolean("cloud_cleanup_enabled", false)
            .commit()

        val afterLocalEdit = store.captureLocal()
        assertEquals("mistral-small-3-2", afterLocalEdit.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("off", afterLocalEdit.liveValues()["pref:formatting_engine"])
        // And subsequent sync preview/merge continues cleanly with the new local values.
        val previewAfter = store.previewRemote(listOf(remote))
        assertEquals("mistral-small-3-2", previewAfter.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("off", previewAfter.liveValues()["pref:formatting_engine"])
    }

    @Test fun `inbound validation enforces symmetric strict booleans and selected_format while allowing future enums`() {
        val prefs = tablet.getSharedPreferences("whisperpin", Context.MODE_PRIVATE)
        prefs.edit().putString("theme_mode", "dark").putString("dictation_language", "fr").commit()
        val store = PreferenceSyncStore(tablet, account)

        val badBool = SyncDocument().record(mapOf("pref:trailing_space" to "yes"), phoneActor)
        assertThrows(IllegalArgumentException::class.java) { store.validateIncoming(listOf(badBool)) }

        val badFormat = SyncDocument().record(mapOf("pref:selected_format" to "not-a-uuid"), phoneActor)
        assertThrows(IllegalArgumentException::class.java) { store.validateIncoming(listOf(badFormat)) }

        val emptyEnum = SyncDocument().record(mapOf("pref:theme_mode" to ""), phoneActor)
        assertThrows(IllegalArgumentException::class.java) { store.validateIncoming(listOf(emptyEnum)) }

        assertFalse(SyncPreferenceContract.isValidPrefName("foo\n"))
        assertThrows(IllegalArgumentException::class.java) {
            val trailingNewlineKey = SyncDocument().record(mapOf("pref:foo\n" to "true"), phoneActor)
            store.validateIncoming(listOf(trailingNewlineKey))
        }

        val initial = store.captureLocal()
        val futureEnums = initial.record(
            mapOf(
                "pref:theme_mode" to "high_contrast",
                "pref:dictation_language" to "es",
                "pref:number_style" to "ROMAN",
                "pref:cloud_cleanup_model" to "lfm3-future-model",
                "pref:formatting_engine" to "neural_v9",
            ),
            phoneActor,
        )
        store.validateIncoming(listOf(futureEnums))
        val merged = store.mergeRemote(listOf(futureEnums))
        assertEquals("high_contrast", merged.liveValues()["pref:theme_mode"])
        assertEquals("dark", prefs.getString("theme_mode", null))
        assertEquals("fr", prefs.getString("dictation_language", null))
    }

    @Test fun `freshly fabricated local invalid preferences cannot bypass baseline check`() {
        tablet.getSharedPreferences("whisperpin", Context.MODE_PRIVATE)
            .edit().putString("cloud_cleanup_model", "fabricated-unknown-model").commit()
        val store = PreferenceSyncStore(tablet, account)
        assertThrows(IllegalArgumentException::class.java) { store.captureLocal() }
        assertThrows(IllegalArgumentException::class.java) { store.previewRemote(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { store.mergeRemote(emptyList()) }
    }

    @Test fun `secret-like preference keys remain strictly rejected even from remote replicas`() {
        val store = PreferenceSyncStore(tablet, account)
        val poisoned = SyncDocument().record(
            mapOf("pref:openrouter_api_key" to "sk-should-never-sync"),
            phoneActor,
        )
        assertThrows(IllegalArgumentException::class.java) {
            store.mergeRemote(listOf(poisoned))
        }
    }

    @Test fun `sync diagnostic formats errors without leaking tokens or user content`() {
        val httpMsg = SyncDiagnostic.formatError(SyncHttpException(401))
        assertTrue(httpMsg.contains("401"))

        val ioMsg = SyncDiagnostic.formatError(IOException("Connection reset for Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig teacher+tag@example.com"))
        assertFalse("Diagnostic must never leak raw bearer tokens", ioMsg.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse("Diagnostic must never leak plus-tagged emails", ioMsg.contains("teacher+tag@example.com"))

        val unwrappedMsg = SyncDiagnostic.formatError(ExecutionException(IllegalArgumentException("bad schema")))
        assertTrue("ExecutionException wrapping IllegalArgumentException must format as data error", unwrappedMsg.startsWith("Erreur de données:"))
        assertFalse("Must not expose ExecutionException wrapper", unwrappedMsg.contains("ExecutionException"))

        val longMsg = SyncDiagnostic.formatError(IOException("x".repeat(500)))
        assertTrue("Diagnostic length must be bounded", longMsg.length <= 240)

        assertEquals(
            "Mode local · appuyer pour connecter",
            SyncDiagnostic.summaryLabel(connected = false, status = "local", deviceCount = 0, lastSyncedAt = 0L),
        )
        assertEquals(
            "Mode local · appuyer pour connecter",
            SyncDiagnostic.summaryLabel(connected = false, status = "synced", deviceCount = 0, lastSyncedAt = 0L),
        )
        assertTrue(
            SyncDiagnostic.summaryLabel(connected = false, status = "data_error", deviceCount = 0, lastSyncedAt = 0L)
                .contains("Erreur", ignoreCase = true),
        )
        assertTrue(
            SyncDiagnostic.summaryLabel(connected = true, status = "synced", deviceCount = 3, lastSyncedAt = 1_700_000_000_000L)
                .contains("3"),
        )
        assertTrue(
            SyncDiagnostic.summaryLabel(connected = true, status = "data_error", deviceCount = 2, lastSyncedAt = 0L)
                .contains("Erreur", ignoreCase = true),
        )
    }

    private class IsolatedDeviceContext(base: Context, private val prefix: String) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences("${prefix}_$name", mode)
    }

    @Test fun `preference sync coordinator records sanitized lastErrorDetail and clears on disconnect`() {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = PreferenceSyncCoordinator.get(app)
        coordinator.disconnect()
        try {
            assertNull(coordinator.lastErrorDetail())

            val ex = java.io.IOException("Connection reset for Bearer secret-token-123 user@example.com")
            coordinator.recordError("network_error", ex)

            assertEquals("network_error", coordinator.status())
            val detail = coordinator.lastErrorDetail()
            assertNotNull(detail)
            assertFalse("Diagnostic must never leak bearer token", detail!!.contains("secret-token-123"))
            assertFalse("Diagnostic must never leak email", detail.contains("user@example.com"))

            coordinator.disconnect()
            assertNull(coordinator.lastErrorDetail())
            assertEquals("local", coordinator.status())
        } finally {
            coordinator.disconnect()
        }
    }

    @Test fun `coordinator notifies observers on repeated recordError calls with same status`() {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = PreferenceSyncCoordinator.get(app)
        coordinator.disconnect()
        var notifications = 0
        val observer = { notifications += 1 }
        coordinator.observe(observer)
        try {
            coordinator.recordError("network_error", IOException("first failure sk-secret1"))
            coordinator.recordError("network_error", IOException("second failure sk-secret2"))

            assertEquals(2, notifications)
            val detail = coordinator.lastErrorDetail()
            assertNotNull(detail)
            assertTrue("Should reflect second error", detail!!.contains("second failure"))
            assertFalse("Must sanitize secret", detail.contains("sk-secret2"))
        } finally {
            coordinator.unobserve(observer)
            coordinator.disconnect()
        }
    }

    @Test fun `main activity renders and updates live sync summary label via coordinator observation`() {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = PreferenceSyncCoordinator.get(app)
        coordinator.disconnect()
        val prefs = app.getSharedPreferences("whisperpin", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("onb_complete", true).commit()

        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
            .create(android.os.Bundle().apply { putString("main_screen", "PREFERENCES") })
            .start().resume()
        try {
            val activity = controller.get()
            val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)

            fun texts(v: android.view.View): List<String> = when (v) {
                is android.widget.TextView -> listOf(v.text.toString())
                is android.view.ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
                else -> emptyList()
            }

            var allTexts = texts(root)
            assertTrue("Should show local mode initially", allTexts.any { it.contains("Mode local") })

            coordinator.recordError("data_error", IllegalArgumentException("bad token secret-123"))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            allTexts = texts(root)
            assertTrue("Should update live sync subtitle on error observation", allTexts.any { it.contains("Erreur") })
        } finally {
            try {
                controller.destroy()
            } finally {
                coordinator.disconnect()
            }
        }
    }
}
