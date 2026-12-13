package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prevents INSTALL_FAILED_VERSION_DOWNGRADE when upgrading devices that already installed
 * earlier preview/meeting builds (Gemma pilots up to 41, 0.9.18 code 47, 0.9.19 code 48).
 */
class AppVersionMonotonicityTest {
    @Test fun androidVersionCodeExceedsAllPreviouslyPublishedPreviewBuilds() {
        assertTrue(
            "versionCode (${BuildConfig.VERSION_CODE}) must be strictly greater than 50 (0.9.21-dictai-tinyasr) to allow in-place updates on all devices",
            BuildConfig.VERSION_CODE >= 51,
        )
        assertEquals("0.9.22-dictai", BuildConfig.VERSION_NAME)
    }
}
