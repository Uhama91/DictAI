import AppKit
import ApplicationServices
import Testing
@testable import DictAI

@MainActor struct TextInsertionTests {
    @Test func returningToAnExternalAppSelectsADestinationForARecoveredDraft() async throws {
        let external = try #require(NSWorkspace.shared.runningApplications.first {
            $0.activationPolicy == .regular &&
            $0.processIdentifier != ProcessInfo.processInfo.processIdentifier && $0.localizedName != nil
        })
        let delivery = TextInsertion()
        NSWorkspace.shared.notificationCenter.post(name: NSWorkspace.didActivateApplicationNotification,
            object: nil, userInfo: [NSWorkspace.applicationUserInfoKey: external])
        await Task.yield()
        #expect(delivery.targetName == external.localizedName)
    }

    @Test func staleAXErrorsTriggerImmediateReProbeWithoutStalling() {
        #expect(TextInsertion.isStaleAXError(.invalidUIElement))
        #expect(TextInsertion.isStaleAXError(.cannotComplete))
        #expect(TextInsertion.isStaleAXError(.failure))
        #expect(!TextInsertion.isStaleAXError(.success))
        #expect(!TextInsertion.isStaleAXError(.attributeUnsupported))
    }
}
