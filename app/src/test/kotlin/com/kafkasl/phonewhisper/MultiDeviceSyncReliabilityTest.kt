package com.kafkasl.phonewhisper

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.IOException
import java.util.UUID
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

    @Test fun `remote replica with newer formatting_engine local and future pref still merges vocabulary without data_error`() {
        val store = PreferenceSyncStore(tablet, account)
        val remote = SyncDocument(emptyMap()).record(
            mapOf(
                "pref:formatting_engine" to "local",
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
        assertEquals("local", merged.liveValues()["pref:formatting_engine"])
        assertEquals("lfm3-future-model", merged.liveValues()["pref:cloud_cleanup_model"])

        val captured = store.captureLocal()
        assertEquals("lfm3-future-model", captured.liveValues()["pref:cloud_cleanup_model"])
        assertEquals("local", captured.liveValues()["pref:formatting_engine"])
        assertEquals("enabled", captured.liveValues()["pref:future_postprocess_flag"])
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

        val ioMsg = SyncDiagnostic.formatError(IOException("Connection reset for Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig user@example.com"))
        assertFalse("Diagnostic must never leak raw bearer tokens", ioMsg.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse("Diagnostic must never leak emails", ioMsg.contains("user@example.com"))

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
