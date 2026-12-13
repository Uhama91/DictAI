import Foundation
import Testing
@testable import DictAICore

struct InsertionTargetRecoveryTests {
    @Test func retriesCaptureOnceWhenTargetBecomesStaleInActiveExternalApp() {
        #expect(InsertionTargetRecovery.shouldRetryStaleCapture(
            alreadyRetried: false,
            externalAppFrontmost: true,
            targetStillFocused: false,
        ) == true)
    }

    @Test func neverRetriesTwiceOrWhenExternalAppIsNotFrontmost() {
        #expect(InsertionTargetRecovery.shouldRetryStaleCapture(
            alreadyRetried: true,
            externalAppFrontmost: true,
            targetStillFocused: false,
        ) == false)
        #expect(InsertionTargetRecovery.shouldRetryStaleCapture(
            alreadyRetried: false,
            externalAppFrontmost: false,
            targetStillFocused: false,
        ) == false)
        #expect(InsertionTargetRecovery.shouldRetryStaleCapture(
            alreadyRetried: false,
            externalAppFrontmost: true,
            targetStillFocused: true,
        ) == false)
    }
}
