package com.kafkasl.phonewhisper

enum class AccessibilityHealthAlert {
    NONE,
    RECONNECT_REQUIRED,
    REVOKED_AFTER_USE,
}

internal object AccessibilityHealthPolicy {
    fun evaluate(status: AccessibilityServiceStatus, wasEverConnected: Boolean): AccessibilityHealthAlert {
        return when (status) {
            AccessibilityServiceStatus.CONNECTED -> AccessibilityHealthAlert.NONE
            AccessibilityServiceStatus.ENABLED_NOT_CONNECTED -> AccessibilityHealthAlert.RECONNECT_REQUIRED
            AccessibilityServiceStatus.DISABLED -> {
                if (wasEverConnected) AccessibilityHealthAlert.REVOKED_AFTER_USE
                else AccessibilityHealthAlert.NONE
            }
        }
    }
}
