import Foundation
import CryptoKit
import DictAICore

/// Default on-disk location of the downloaded GGUF weights, outside the app bundle and outside backups of the APK.
enum LocalModelLocation {
    static var root: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("DictAI/models", isDirectory: true)
    }
    static func modelURL(for artifact: LocalLlmModelArtifact, root: URL? = nil) -> URL {
        (root ?? Self.root).appendingPathComponent(artifact.fileName)
    }
    /// Fast integrity probe: a regular file with the exact benchmark size. Full SHA-256 is checked after every download.
    static func installedURL(for artifact: LocalLlmModelArtifact = .lfm3, root: URL? = nil) -> URL? {
        let file = modelURL(for: artifact, root: root)
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: file.path),
              attributes[.type] as? FileAttributeType == .typeRegular,
              (attributes[.size] as? NSNumber)?.int64Value == artifact.expectedSizeBytes else { return nil }
        return file
    }
}

/// Downloads `LFM3-1.7B-QAD-Q4_0.gguf` once, verifies its exact byte length and SHA-256, then publishes it atomically.
@MainActor final class LocalModelStore: ObservableObject {
    typealias SessionFactory = (URLSessionDelegate) -> URLSession
    let root: URL
    let artifact: LocalLlmModelArtifact
    @Published private(set) var installed = false
    @Published private(set) var downloading = false
    @Published private(set) var progress: Double = 0
    @Published private(set) var statusText = ""
    @Published private(set) var modelURL: URL?
    private let makeSession: SessionFactory
    private var session: URLSession?
    private var task: URLSessionDownloadTask?
    private var delegate: LocalModelDownloadDelegate?
    private var transfer = UUID()

    init(root: URL? = nil, artifact: LocalLlmModelArtifact = .lfm3,
         sessionFactory: @escaping SessionFactory = { URLSession(configuration: .ephemeral, delegate: $0, delegateQueue: nil) }) {
        self.root = root ?? LocalModelLocation.root
        self.artifact = artifact
        self.makeSession = sessionFactory
        refresh()
    }

    var targetURL: URL { LocalModelLocation.modelURL(for: artifact, root: root) }
    var partURL: URL { targetURL.appendingPathExtension("part") }

    func refresh() {
        installed = LocalModelLocation.installedURL(for: artifact, root: root) != nil
        modelURL = installed ? targetURL : nil
        guard !downloading, statusText.isEmpty else { return }
        statusText = installed ? "Modèle LFM3 1.7B installé sur ce Mac."
            : "Téléchargez LFM3 1.7B une seule fois (1 Go) : il reste sur ce Mac."
    }

    func download() {
        guard !downloading else { return }
        do {
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try? FileManager.default.removeItem(at: partURL)
        } catch {
            statusText = "Dossier du modèle inaccessible : " + error.localizedDescription
            return
        }
        downloading = true; progress = 0; statusText = "Téléchargement de LFM3 1.7B…"
        let token = UUID(); transfer = token
        let delegate = LocalModelDownloadDelegate(partURL: partURL, onProgress: { [weak self] value in
            Task { @MainActor [weak self] in
                guard let self, self.transfer == token else { return }
                self.progress = value
            }
        }, onFinish: { [weak self] result in
            Task { @MainActor [weak self] in
                guard let self, self.transfer == token else { return }
                self.finish(result)
            }
        })
        let session = makeSession(delegate)
        let task = session.downloadTask(with: artifact.downloadURL)
        self.delegate = delegate; self.session = session; self.task = task
        task.resume()
    }

    func cancel() {
        transfer = UUID()
        task?.cancel(); session?.invalidateAndCancel()
        task = nil; session = nil; delegate = nil
        if downloading { downloading = false; progress = 0; statusText = "Téléchargement annulé." }
        try? FileManager.default.removeItem(at: partURL)
    }

    func delete() {
        cancel()
        do {
            if FileManager.default.fileExists(atPath: targetURL.path) { try FileManager.default.removeItem(at: targetURL) }
            installed = false; modelURL = nil; statusText = "Modèle supprimé. Cet espace disque est libéré."
        } catch {
            statusText = "Le modèle n’a pas pu être supprimé : " + error.localizedDescription
        }
    }

    private func finish(_ result: Result<Void, Error>) {
        session?.finishTasksAndInvalidate(); session = nil; task = nil; delegate = nil
        switch result {
        case .failure(let error):
            downloading = false; progress = 0
            let cancelled = (error as NSError).code == NSURLErrorCancelled
            statusText = cancelled ? "Téléchargement annulé." : "Téléchargement interrompu : " + error.localizedDescription
            try? FileManager.default.removeItem(at: partURL)
        case .success:
            statusText = "Vérification de l’intégrité du modèle…"
            let part = partURL, target = targetURL, artifact = artifact
            Task {
                let outcome = await Task.detached(priority: .userInitiated) {
                    Result { try LocalModelStore.publish(part: part, target: target, artifact: artifact) }
                }.value
                self.apply(outcome)
            }
        }
    }

    private func apply(_ result: Result<Void, Error>) {
        downloading = false
        switch result {
        case .success:
            installed = true; modelURL = targetURL; progress = 1
            statusText = "Modèle LFM3 1.7B installé et vérifié par empreinte SHA-256."
        case .failure(let error):
            progress = 0; statusText = error.localizedDescription
            try? FileManager.default.removeItem(at: partURL)
            installed = LocalModelLocation.installedURL(for: artifact, root: root) != nil
            modelURL = installed ? targetURL : nil
        }
    }

    private nonisolated static func publish(part: URL, target: URL, artifact: LocalLlmModelArtifact) throws {
        let attributes = try FileManager.default.attributesOfItem(atPath: part.path)
        let size = (attributes[.size] as? NSNumber)?.int64Value ?? -1
        guard size == artifact.expectedSizeBytes else {
            throw DataError.invalid("Le fichier téléchargé est incomplet (\(max(0, size)) octets sur \(artifact.expectedSizeBytes)). Le modèle n’est pas installé.")
        }
        guard try sha256(of: part) == artifact.sha256 else {
            throw DataError.invalid("L’empreinte SHA-256 du modèle est invalide. Le fichier a été supprimé.")
        }
        try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        if FileManager.default.fileExists(atPath: target.path) { try FileManager.default.removeItem(at: target) }
        try FileManager.default.moveItem(at: part, to: target)
    }

    private nonisolated static func sha256(of url: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hasher = SHA256()
        while let chunk = try handle.read(upToCount: 1 << 20), !chunk.isEmpty { hasher.update(data: chunk) }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }
}

/// Moves the URLSession temporary file to our `.part` path before the system deletes it, then reports the outcome once.
private final class LocalModelDownloadDelegate: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    private let partURL: URL
    private let onProgress: (Double) -> Void
    private let onFinish: (Result<Void, Error>) -> Void
    private let lock = NSLock()
    private var finished = false

    init(partURL: URL, onProgress: @escaping (Double) -> Void, onFinish: @escaping (Result<Void, Error>) -> Void) {
        self.partURL = partURL; self.onProgress = onProgress; self.onFinish = onFinish
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard totalBytesExpectedToWrite > 0 else { return }
        onProgress(min(1, Double(totalBytesWritten) / Double(totalBytesExpectedToWrite)))
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        if let http = downloadTask.response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            complete(.failure(DataError.invalid("Le serveur du modèle a répondu \(http.statusCode). Le modèle n’est pas installé.")))
            return
        }
        do {
            try FileManager.default.createDirectory(at: partURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            if FileManager.default.fileExists(atPath: partURL.path) { try FileManager.default.removeItem(at: partURL) }
            try FileManager.default.moveItem(at: location, to: partURL)
            complete(.success(()))
        } catch {
            complete(.failure(error))
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error { complete(.failure(error)) }
    }

    private func complete(_ result: Result<Void, Error>) {
        lock.lock()
        let first = !finished
        finished = true
        lock.unlock()
        guard first else { return }
        onFinish(result)
    }
}
