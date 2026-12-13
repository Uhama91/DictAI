import Foundation
import Testing
import CryptoKit
import DictAICore
@testable import DictAI

@Suite(.serialized) @MainActor struct LocalModelStoreTests {
    @Test func verifiedDownloadPublishesAtomicallyAndDeleteRemovesTheModel() async throws {
        let payload = Data("modele local de test".utf8)
        LocalModelTestProtocol.payload = payload
        let artifact = artifact(name: "LFM3-test.gguf", size: Int64(payload.count), sha256: Self.sha256(payload))
        let root = location()
        let deleteCallbacks = CallCounter()
        let store = makeStore(root: root, artifact: artifact, onDelete: { deleteCallbacks.increment() })
        #expect(!store.installed && store.modelURL == nil)
        #expect(store.statusText.contains("Téléchargez"))

        store.download()
        await settle { store.installed }
        #expect(store.installed)
        #expect(store.progress == 1)
        #expect(store.modelURL == root.appendingPathComponent("LFM3-test.gguf"))
        let installedURL = try #require(store.modelURL)
        #expect(try Data(contentsOf: installedURL) == payload)
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("LFM3-test.gguf.part").path))

        store.delete()
        #expect(deleteCallbacks.value == 1)
        #expect(!store.installed && store.modelURL == nil)
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("LFM3-test.gguf").path))
    }

    @Test func checksumMismatchNeverPublishesTheModel() async throws {
        let payload = Data("modele corrompu".utf8)
        LocalModelTestProtocol.payload = payload
        let artifact = artifact(name: "LFM3-bad.gguf", size: Int64(payload.count), sha256: String(repeating: "0", count: 64))
        let root = location()
        let store = makeStore(root: root, artifact: artifact)
        store.download()
        await settle { !store.downloading && store.statusText.contains("SHA-256") }
        #expect(!store.installed)
        #expect(store.statusText.contains("SHA-256"))
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("LFM3-bad.gguf").path))
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("LFM3-bad.gguf.part").path))
    }

    @Test func incompleteDownloadIsRejectedBeforePublication() async throws {
        let payload = Data("modele tronque".utf8)
        LocalModelTestProtocol.payload = payload
        let artifact = artifact(name: "LFM3-short.gguf", size: Int64(payload.count + 10), sha256: Self.sha256(payload))
        let root = location()
        let store = makeStore(root: root, artifact: artifact)
        store.download()
        await settle { !store.downloading && store.statusText.contains("incomplet") }
        #expect(!store.installed)
        #expect(store.statusText.contains("incomplet"))
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("LFM3-short.gguf").path))
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("LFM3-short.gguf.part").path))
    }

    @Test func cancelDuringVerificationCleansUpAndPreservesCancelledStatus() async throws {
        let payload = Data("modele pendant verification".utf8)
        LocalModelTestProtocol.payload = payload
        let artifact = artifact(name: "LFM3-cancel-verify.gguf", size: Int64(payload.count), sha256: Self.sha256(payload))
        let root = location()
        let verificationStarted = CallCounter()
        let allowFinish = DispatchSemaphore(value: 0)
        let store = makeStore(root: root, artifact: artifact, publisher: { part, target, art, _ in
            verificationStarted.increment()
            allowFinish.wait()
            // Simulate moveItem winning the race right after cancel() ran on MainActor.
            try LocalModelStore.publish(part: part, target: target, artifact: art, isCancelled: { false })
        })

        store.download()
        await settle { verificationStarted.value == 1 && store.statusText == "Vérification de l’intégrité du modèle…" }

        store.cancel()
        #expect(!store.downloading)
        #expect(store.statusText == "Téléchargement annulé.")

        allowFinish.signal()
        try? await Task.sleep(nanoseconds: 100_000_000)

        #expect(!store.installed)
        #expect(store.modelURL == nil)
        #expect(!store.downloading)
        #expect(store.statusText == "Téléchargement annulé.")
        #expect(!FileManager.default.fileExists(atPath: store.targetURL.path))
        #expect(!FileManager.default.fileExists(atPath: store.partURL.path))
    }

    @Test func refreshResyncsStatusTextWhenModelChangesOnDisk() async throws {
        let payload = Data("modele sur disque".utf8)
        LocalModelTestProtocol.payload = payload
        let artifact = artifact(name: "LFM3-refresh.gguf", size: Int64(payload.count), sha256: Self.sha256(payload))
        let root = location()
        let store = makeStore(root: root, artifact: artifact)
        store.download()
        await settle { store.installed }
        #expect(store.statusText.contains("installé"))

        // External removal on disk must clear installed AND update statusText on refresh().
        try FileManager.default.removeItem(at: store.targetURL)
        store.refresh()
        #expect(!store.installed)
        #expect(store.modelURL == nil)
        #expect(store.statusText.contains("Téléchargez"))

        // External restoration on disk must also resync statusText on refresh().
        try payload.write(to: store.targetURL)
        store.refresh()
        #expect(store.installed)
        #expect(store.modelURL == store.targetURL)
        #expect(store.statusText.contains("installé"))
    }

    private func artifact(name: String, size: Int64, sha256: String) -> LocalLlmModelArtifact {
        LocalLlmModelArtifact(fileName: name, expectedSizeBytes: size, sha256: sha256,
                              downloadURL: URL(string: "https://models.invalid/" + name)!)
    }
    private func makeStore(root: URL, artifact: LocalLlmModelArtifact,
                           onDelete: @escaping LocalModelStore.DeleteHandler = {},
                           publisher: @escaping LocalModelStore.ModelPublisher = {
                               try LocalModelStore.publish(part: $0, target: $1, artifact: $2, isCancelled: $3)
                           }) -> LocalModelStore {
        LocalModelStore(root: root, artifact: artifact, onDelete: onDelete, publisher: publisher) { delegate in
            let configuration = URLSessionConfiguration.ephemeral
            configuration.protocolClasses = [LocalModelTestProtocol.self]
            return URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
        }
    }
    private func location() -> URL { FileManager.default.temporaryDirectory.appendingPathComponent("dictai-model-" + UUID().uuidString) }
    private func settle(_ condition: () -> Bool, attempts: Int = 300) async {
        for _ in 0..<attempts {
            if condition() { return }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
    }
    private static func sha256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }
}

private final class LocalModelTestProtocol: URLProtocol {
    static var payload = Data()
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let response = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: "HTTP/1.1",
                                       headerFields: ["Content-Length": String(Self.payload.count)])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Self.payload)
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}

private final class CallCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.lock(); defer { lock.unlock() }; return count }
    func increment() { lock.lock(); count += 1; lock.unlock() }
}
