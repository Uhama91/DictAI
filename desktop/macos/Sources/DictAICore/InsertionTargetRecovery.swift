import Foundation

public enum InsertionTargetRecovery {
    public static func shouldRetryStaleCapture(
        alreadyRetried: Bool,
        externalAppFrontmost: Bool,
        targetStillFocused: Bool
    ) -> Bool {
        !alreadyRetried && externalAppFrontmost && !targetStillFocused
    }
}
