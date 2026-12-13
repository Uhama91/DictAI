import Foundation
import Testing
import DictAICore
@testable import DictAI

@MainActor struct LibraryStoreTests {
    @Test func syncedFormatSelectionIsHonoredWithNormalFallbackForLegacyFormats() throws {
        let store = try LibraryStore(root: location())
        store.setPreference("selected_format", "email")
        #expect(store.preference("selected_format", default: "normal") == "email")
        #expect(store.document.values["pref:selected_format"] == "email")
        #expect(try LibraryStore(root: store.root).preference("selected_format", default: "normal") == "email")

        // Legacy custom identifiers merge inbound but always resolve to Normal.
        let custom = "33333333-3333-4333-8333-333333333333"
        store.error = nil
        store.setPreference("selected_format", custom)
        #expect(store.error != nil)
        #expect(store.preference("selected_format", default: "normal") == "email")
        try store.commit(store.document.setting("pref:selected_format", value: custom, actor: store.actor))
        #expect(store.document.values["pref:selected_format"] == custom)
        #expect(store.preference("selected_format", default: "normal") == "normal")
        try store.commit(store.document.setting("format:" + custom,
                                                 value: #"{"name":"Compte-rendu","instructions":"Décisions et actions."}"#,
                                                 actor: store.actor))
        #expect(store.preference("selected_format", default: "normal") == "normal")
    }
    @Test func retiredLocalSettingsCannotPreventLoadingExistingNotes() throws {
        let root = location()
        let store = try LibraryStore(root: root)
        _ = try store.createNote(text: "Ma note conservée")
        let file = root.appendingPathComponent("mac-preferences.json")
        let legacy = Data("{\"intelligentPunctuation\":true}".utf8)
        try legacy.write(to: file)
        let restored = try LibraryStore(root: root)
        #expect(restored.notes.map(\.text) == ["Ma note conservée"])
        #expect(try Data(contentsOf: file) == legacy)
    }
    func location() -> URL { FileManager.default.temporaryDirectory.appendingPathComponent("dictai-test-" + UUID().uuidString) }
    @Test func manualDraftIsReadyForCorrectionWithoutStartingMicrophone() throws {
        let model = try AppModel(root: location())
        model.edit("Une note tapée dans le panneau")
        #expect(model.state == .review)
        #expect(model.library.loadDraft()?.text == "Une note tapée dans le panneau")
    }
    @Test func persistenceSurvivesRelaunchIncludingTombstones() throws {
        let root = location()
        let first = try LibraryStore(root: root)
        let note = try first.createNote(text: "Une note locale")
        let second = try LibraryStore(root: root)
        #expect(second.notes.map(\.text) == ["Une note locale"])
        #expect(first.actor == second.actor)
        second.deleteNote(note.id)
        let third = try LibraryStore(root: root)
        #expect(third.notes.isEmpty)
        #expect(third.document.entries["deletion:" + note.id]?.value != nil)
    }
    @Test func switchingAccountsNeverUploadsPreviousAccountData() throws {
        let store = try LibraryStore(root: location())
        _ = try store.createNote(text: "Local")
        try store.switchScope("11111111-1111-4111-8111-111111111111")
        #expect(store.notes.isEmpty)
        _ = try store.createNote(text: "Premier compte")
        try store.switchScope("22222222-2222-4222-8222-222222222222")
        #expect(store.notes.isEmpty)
        try store.switchScope(nil)
        #expect(store.notes.map(\.text) == ["Local"])
        try store.switchScope("11111111-1111-4111-8111-111111111111")
        #expect(store.notes.map(\.text) == ["Premier compte"])
    }
    @Test func openEditorSavesSeparateCopyAfterRemoteEdit() throws {
        let store = try LibraryStore(root: location())
        var editor = try store.createNote(text: "Version initiale")
        let base = store.document.values["note:" + editor.id]
        var remote = editor; remote.text = "Retouche téléphone"
        let incoming = try store.document.saving(remote, actor: "22222222-2222-4222-8222-222222222222")
        try store.commit(incoming, notify: false)
        editor.text = "Retouche Mac"
        let preserved = try store.save(editor, basedOn: base)
        #expect(preserved.id != editor.id)
        #expect(Set(store.notes.map(\.text)) == Set(["Retouche téléphone", "Retouche Mac"]))
    }
    @Test func corruptLibraryIsNeverSilentlyReplaced() throws {
        let root = location()
        let store = try LibraryStore(root: root)
        let file = store.directory.appendingPathComponent("library.json")
        let corrupt = Data("broken JSON".utf8)
        try corrupt.write(to: file)
        #expect(throws: (any Error).self) { try LibraryStore(root: root) }
        #expect(try Data(contentsOf: file) == corrupt)
    }
    @Test func failedAccountLibraryRestoreSuspendsSyncBeforeNetwork() async throws {
        let store = try LibraryStore(root: location())
        _ = try store.createNote(text: "Brouillon sans compte")
        let user = "11111111-1111-4111-8111-111111111111"
        try store.switchScope(user)
        let file = store.directory.appendingPathComponent("library.json")
        try store.switchScope(nil)
        try Data("broken JSON".utf8).write(to: file)
        let account = AccountController()
        let session = AccountSession(userId: user, email: "test@example.invalid", accessToken: "test-only", refreshToken: "test-only", expiresAt: .distantFuture)
        try account.restore(data: JSONEncoder().encode(session))
        #expect(throws: (any Error).self) { try store.switchScope(user) }
        let sync = SyncCoordinator(library: store, account: account)
        await sync.sync()
        #expect(sync.status.hasPrefix("Synchronisation suspendue"))
        #expect(sync.lastSync == nil)
        #expect(!sync.busy)
        #expect(store.notes.map(\.text) == ["Brouillon sans compte"])
    }
    @Test func autoTitleHandlesLongEmojiDictation() throws {
        let store = try LibraryStore(root: location())
        let text = String(repeating: "🐈", count: 80)
        let note = try store.createNote(text: text)
        #expect(note.text == text)
        #expect(note.title.utf16.count <= 80)
        try store.document.validateContent()
    }
    @Test func failedAtomicWriteDoesNotAdvanceMemory() throws {
        let root = location()
        let store = try LibraryStore(root: root)
        let old = store.document
        let path = store.directory.appendingPathComponent("library.json")
        try FileManager.default.createDirectory(at: path, withIntermediateDirectories: false)
        #expect(throws: (any Error).self) { try store.createNote(text: "Ne doit pas sembler enregistrée") }
        #expect(store.document == old)
    }
    @Test func libraryStoreEnforcesStrictOutboundSetPreferenceAndAllowsMergedRemoteForwardCompatiblePref() throws {
        let store = try LibraryStore(root: location())
        let phoneActor = "11111111-1111-4111-8111-111111111111"
        let macActor = "22222222-2222-4222-8222-222222222222"

        store.setPreference("formatting_engine", "local")
        #expect(store.error == nil)
        #expect(store.preference("formatting_engine", default: "off") == "local")

        store.error = nil
        store.setPreference("formatting_engine", "neural_v9")
        #expect(store.error != nil)
        #expect(store.preference("formatting_engine", default: "off") == "local")

        var remoteDoc = SyncDocument()
        remoteDoc = try remoteDoc.recording([
            "pref:formatting_engine": "neural_v9",
            "pref:future_android_pref": "hello"
        ], actor: phoneActor)
        let mergeStore = try LibraryStore(root: location())
        try mergeStore.commit(try NoteMerge.merge(local: mergeStore.document, remote: [remoteDoc], actor: macActor))
        #expect(mergeStore.preference("formatting_engine", default: "off") == "neural_v9")
        #expect(mergeStore.document.values["pref:future_android_pref"] == "hello")

        store.error = nil
        store.setPreference("theme_mode", "dark")
        #expect(store.error == nil)
        #expect(store.preference("theme_mode", default: "system") == "dark")
    }
}
