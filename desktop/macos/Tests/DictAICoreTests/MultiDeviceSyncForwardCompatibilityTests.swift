import Foundation
import Testing
@testable import DictAICore
@testable import DictAI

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

    @Test func incomingReplicaRejectsSecretKeyTombstones() throws {
        let poisonedTombstone = SyncDocument(entries: [
            "pref:auth_token": SyncEntry(value: nil, stamp: SyncStamp(counter: 1, actor: phoneActor))
        ])
        #expect(throws: (any Error).self) {
            try poisonedTombstone.validateIncomingContent()
        }
    }

    @Test func incomingReplicaRejectsControlCharactersAndOversizedValues() throws {
        let controlCharDoc = SyncDocument(entries: [
            "pref:custom_setting": SyncEntry(value: "hello\u{001F}world", stamp: SyncStamp(counter: 1, actor: phoneActor))
        ])
        #expect(throws: (any Error).self) {
            try controlCharDoc.validateIncomingContent()
        }

        let oversizedDoc = SyncDocument(entries: [
            "pref:custom_setting": SyncEntry(value: String(repeating: "a", count: 300), stamp: SyncStamp(counter: 1, actor: phoneActor))
        ])
        #expect(throws: (any Error).self) {
            try oversizedDoc.validateIncomingContent()
        }
    }

    @Test func incomingReplicaRejectsTrailingNewlineInKeyName() throws {
        #expect(throws: (any Error).self) {
            try PreferenceContract.validateIncoming(key: "pref:foo\n", value: "true")
        }
    }

    @Test func strictOutboundValidationRejectsLocalEngineWhileIncomingAcceptsIt() throws {
        #expect(throws: (any Error).self) {
            try PreferenceContract.validate(key: "pref:formatting_engine", value: "local")
        }
        try PreferenceContract.validateIncoming(key: "pref:formatting_engine", value: "local")
    }

    @Test func noteMergePreservesForwardCompatiblePreferenceTombstone() throws {
        var doc1 = SyncDocument()
        doc1 = try doc1.recording(["pref:future_pref": "1"], actor: phoneActor)
        var doc2 = doc1
        doc2 = try doc2.setting("pref:future_pref", value: nil, actor: phoneActor)

        let merged = try NoteMerge.merge(local: SyncDocument(), remote: [doc2], actor: macActor)
        #expect(merged.entries["pref:future_pref"]?.value == nil)
    }

    @Test @MainActor func libraryStoreEnforcesStrictOutboundSetPreferenceAndAllowsMergedRemoteForwardCompatiblePref() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let store = try LibraryStore(root: tmp)

        // Strict outbound validation rejects invalid local preference value / unknown key via setPreference
        store.setPreference("formatting_engine", "local")
        #expect(store.error != nil)
        #expect(store.preference("formatting_engine", default: "off") == "off")

        // But a merged remote document containing a forward-compatible pref or formatting_engine="local" commits cleanly via validateIncomingContent()
        var remoteDoc = SyncDocument()
        remoteDoc = try remoteDoc.recording([
            "pref:formatting_engine": "local",
            "pref:future_android_pref": "hello"
        ], actor: phoneActor)
        try store.commit(try NoteMerge.merge(local: store.document, remote: [remoteDoc], actor: macActor))
        #expect(store.preference("formatting_engine", default: "off") == "local")
        #expect(store.document.values["pref:future_android_pref"] == "hello")

        // And valid local setPreference succeeds
        store.error = nil
        store.setPreference("theme_mode", "dark")
        #expect(store.error == nil)
        #expect(store.preference("theme_mode", default: "system") == "dark")
    }

    @Test func inboundValidationSymmetryEnforcesStrictBooleansAndSelectedFormatWhileAllowingFutureEnums() throws {
        // Strict booleans & selected_format must be rejected inbound
        #expect(throws: (any Error).self) {
            try PreferenceContract.validateIncoming(key: "pref:trailing_space", value: "yes")
        }
        #expect(throws: (any Error).self) {
            try PreferenceContract.validateIncoming(key: "pref:show_transcript", value: "1")
        }
        #expect(throws: (any Error).self) {
            try PreferenceContract.validateIncoming(key: "pref:selected_format", value: "not-a-uuid")
        }
        #expect(throws: (any Error).self) {
            try PreferenceContract.validateIncoming(key: "pref:theme_mode", value: "")
        }

        // Future enum values on known enum keys must be accepted inbound, rejected outbound
        for (key, value) in [
            ("pref:theme_mode", "high_contrast"),
            ("pref:dictation_language", "es"),
            ("pref:number_style", "ROMAN"),
            ("pref:cloud_cleanup_model", "lfm3-future-model"),
            ("pref:formatting_engine", "local"),
        ] {
            try PreferenceContract.validateIncoming(key: key, value: value)
            #expect(throws: (any Error).self) {
                try PreferenceContract.validate(key: key, value: value)
            }
        }
    }
}
