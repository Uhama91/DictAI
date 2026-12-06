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
    }    @Test fun `preference sync coordinator records sanitized lastErrorDetail and clears on disconnect`() {
        val app = RuntimeEnvironment.getApplication()
        val coordinator = PreferenceSyncCoordinator.get(app)
        
        assertNull(coordinator.lastErrorDetail())

        val ex = java.io.IOException("Connection timeout for Bearer secret-token-123 user@example.com")
        val prefs = app.getSharedPreferences("dictai_sync_status", Context.MODE_PRIVATE)
        prefs.edit().putString("status", "network_error").putString("last_error_detail", SyncDiagnostic.formatError(ex)).commit()

        val detail = coordinator.lastErrorDetail()
        assertNotNull(detail)
        assertFalse("Diagnostic must never leak bearer token", detail!!.contains("secret-token-123"))
        assertFalse("Diagnostic must never leak email", detail.contains("user@example.com"))

        coordinator.disconnect()
        assertNull(coordinator.lastErrorDetail())
    }

    @Test fun `main activity renders sync summary label correctly`() {
        val app = RuntimeEnvironment.getApplication()
        val label = SyncDiagnostic.summaryLabel(PreferenceSyncCoordinator.get(app))
        assertNotNull(label)
        assertTrue(label.contains("local", ignoreCase = true) || label.contains("Synchronisé", ignoreCase = true))
    }
}