import Foundation
import Testing
@testable import DictAI
@testable import DictAICore

@MainActor struct VocabularyViewTests {
    @Test func hundredVocabularyEntriesAreAllStoredAndFilterableToTheLastItem() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("dictai-vocab-test-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let store = try LibraryStore(directory: dir, actor: "11111111-1111-4111-8111-111111111111")
        for index in 1...100 {
            try store.addVocabulary("terme\(index) => Valeur\(index)")
        }
        #expect(store.vocabulary.count == 100)
        let matches = store.vocabulary.filter { $0.value.localizedCaseInsensitiveContains("Valeur100") }
        #expect(matches.count == 1)
        #expect(matches.first?.value == "terme100 => Valeur100")
    }
}
