import Foundation
import Testing
@testable import DictAICore

struct MultiDeviceSyncForwardCompatibilityTests {
    let phoneActor = "11111111-1111-4111-8111-111111111111"
    let macActor = "22222222-2222-4222-8222-222222222222"

    @Test func incomingReplicaWithFuturePreferenceAndLocalEngineMergesCleanlyWithoutBlockingNotesOrVocabulary() throws {
        var phoneDoc = SyncDocument()
        phoneDoc = try phoneDoc.recording([
            "pref:formatting_engine": "local",
            "pref:cloud_cleanup_model": "future-cloud-model-2027",
            "pref:future_android_pref": "true",
            "pref:dictation_language": "en",
            Vocabulary.key("didi => Dydy"): "didi => Dydy",
        ], actor: phoneActor)

        try phoneDoc.validateIncomingContent()

        let merged = try NoteMerge.merge(local: SyncDocument(), remote: [phoneDoc], actor: macActor)
        #expect(merged.values["pref:dictation_language"] == "en")
        #expect(merged.values[Vocabulary.key("didi => Dydy")] == "didi => Dydy")
        #expect(merged.values["pref:future_android_pref"] == "true")
        #expect(merged.values["pref:formatting_engine"] == "local")
    }

    @Test func incomingReplicaStillRejectsSecretNamedPreferenceKeys() throws {
        let poisoned = SyncDocument(entries: [
            "pref:api_key": SyncEntry(value: "sk-secret", stamp: SyncStamp(counter: 1, actor: phoneActor))
        ])
        #expect(throws: (any Error).self) {
            try poisoned.validateIncomingContent()
        }
    }
}
