package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessibilityPersistenceAndTargetTrackerTest {

    @Test fun `tracker remembers last external editable target within TTL and evicts on app change`() {
        val evicted = mutableListOf<String>()
        var clock = 1_000L
        val tracker = LastFocusedTargetTracker<String>(
            ownPackageName = "com.uhama.whisperpin",
            ttlMs = 30_000L,
            nowMs = { clock },
            onEvict = { evicted += it },
        )

        tracker.record(packageName = "com.whatsapp", target = "node-wa", isSensitive = false)
        assertEquals("node-wa", tracker.current(activeExternalPackage = "com.whatsapp"))

        // Switching to DictAI itself must NOT evict the external target (user tapped the pill).
        tracker.onWindowPackageChanged("com.uhama.whisperpin")
        assertEquals("node-wa", tracker.current(activeExternalPackage = "com.whatsapp"))

        // Switching to a different external app MUST evict the previous node immediately.
        tracker.onWindowPackageChanged("com.android.chrome")
        assertNull(tracker.current(activeExternalPackage = "com.android.chrome"))
        assertEquals(listOf("node-wa"), evicted)
    }

    @Test fun `tracker rejects DictAI views, sensitive password fields, and expired targets`() {
        var clock = 1_000L
        val tracker = LastFocusedTargetTracker<String>(
            ownPackageName = "com.uhama.whisperpin",
            ttlMs = 10_000L,
            nowMs = { clock },
        )

        tracker.record(packageName = "com.uhama.whisperpin", target = "self-node", isSensitive = false)
        assertNull(tracker.current(activeExternalPackage = null))

        tracker.record(packageName = "com.bank.app", target = "pwd-node", isSensitive = true)
        assertNull(tracker.current(activeExternalPackage = "com.bank.app"))

        tracker.record(packageName = "com.openai.chatgpt", target = "prompt-node", isSensitive = false)
        assertEquals("prompt-node", tracker.current(activeExternalPackage = "com.openai.chatgpt"))

        clock += 10_001L
        assertNull(tracker.current(activeExternalPackage = "com.openai.chatgpt"))
    }

    @Test fun `tracker preserves remembered target across IME active packages and clones under lock`() {
        var clock = 1_000L
        val clones = mutableListOf<String>()
        lateinit var tracker: LastFocusedTargetTracker<String>
        tracker = LastFocusedTargetTracker<String>(
            ownPackageName = "com.uhama.whisperpin",
            ttlMs = 30_000L,
            nowMs = { clock },
            cloneTarget = { target ->
                assertTrue("cloneTarget must execute inside synchronized lock", Thread.holdsLock(tracker))
                val cloned = "$target-clone-${clones.size + 1}"
                clones += cloned
                cloned
            },
        )

        tracker.record(packageName = "com.whatsapp", target = "node-wa", isSensitive = false)

        // Switching to or probing while an IME is the active window package must NOT discard the external target.
        tracker.onWindowPackageChanged("com.google.android.inputmethod.latin")
        assertEquals("node-wa-clone-1", tracker.current(activeExternalPackage = "com.google.android.inputmethod.latin"))
        assertEquals("node-wa-clone-2", tracker.current(activeExternalPackage = "com.android.inputmethod.gboard"))

        // Unrelated non-IME external app still rejects in current().
        assertNull(tracker.current(activeExternalPackage = "com.android.chrome"))
        assertEquals(2, clones.size)
    }

    @Test fun `tracker returns null cleanly if cloneTarget throws on dead node`() {
        val tracker = LastFocusedTargetTracker<String>(
            ownPackageName = "com.uhama.whisperpin",
            cloneTarget = { throw IllegalStateException("node already recycled") },
        )
        tracker.record(packageName = "com.whatsapp", target = "dead-node", isSensitive = false)
        assertNull(tracker.current(activeExternalPackage = "com.whatsapp"))
    }

    @Test fun `selectBestInsertionCandidate falls back to refreshed remembered target when live focus vanishes`() {
        val chosen = selectBestInsertionCandidate(
            liveCandidates = listOf("non-editable-root"),
            rememberedCandidate = "remembered-webview-input",
            isFocused = { false },
            isKnownEditable = { it == "remembered-webview-input" },
            isKnownFallback = { it == "remembered-webview-input" },
        )
        assertEquals("remembered-webview-input", chosen)

        // When a live focused editable exists, it always wins over remembered.
        val liveWins = selectBestInsertionCandidate(
            liveCandidates = listOf("live-focused-edittext"),
            rememberedCandidate = "remembered-webview-input",
            isFocused = { it == "live-focused-edittext" },
            isKnownEditable = { true },
            isKnownFallback = { true },
        )
        assertEquals("live-focused-edittext", liveWins)
    }

    @Test fun `health policy distinguishes first-time disabled from HyperOS disconnect and post-use revocation`() {
        assertEquals(
            AccessibilityHealthAlert.NONE,
            AccessibilityHealthPolicy.evaluate(AccessibilityServiceStatus.DISABLED, wasEverConnected = false),
        )
        assertEquals(
            AccessibilityHealthAlert.RECONNECT_REQUIRED,
            AccessibilityHealthPolicy.evaluate(AccessibilityServiceStatus.ENABLED_NOT_CONNECTED, wasEverConnected = false),
        )
        assertEquals(
            AccessibilityHealthAlert.REVOKED_AFTER_USE,
            AccessibilityHealthPolicy.evaluate(AccessibilityServiceStatus.DISABLED, wasEverConnected = true),
        )
        assertEquals(
            AccessibilityHealthAlert.NONE,
            AccessibilityHealthPolicy.evaluate(AccessibilityServiceStatus.CONNECTED, wasEverConnected = true),
        )
    }

    @Test fun `health store persists connected history locally`() {
        val context = RuntimeEnvironment.getApplication()
        val store = AccessibilityHealthStore(context)
        assertFalse(store.wasEverConnected)
        store.markConnected(nowMs = 123_456L)
        assertTrue(AccessibilityHealthStore(context).wasEverConnected)
        assertEquals(123_456L, AccessibilityHealthStore(context).lastConnectedAtMs)
    }
}
