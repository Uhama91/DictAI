import Foundation
import Darwin
import DictAICore

/// Owns the live `llama-server` child so quitting DictAI can stop it synchronously from AppKit's terminate notification.
final class LocalLlmProcessRegistry: @unchecked Sendable {
    static let shared = LocalLlmProcessRegistry()
    private let lock = NSLock()
    private var process: Process?

    func adopt(_ process: Process) { lock.lock(); self.process = process; lock.unlock() }
    func release(_ process: Process) { lock.lock(); if self.process === process { self.process = nil }; lock.unlock() }

    func terminateSynchronously() {
        lock.lock()
        let current = process
        process = nil
        lock.unlock()
        guard let current, current.isRunning else { return }
        current.terminate()
        let deadline = Date().addingTimeInterval(2)
        while current.isRunning && Date() < deadline { usleep(25_000) }
        if current.isRunning { kill(current.processIdentifier, SIGKILL) }
    }
}

/// Persistent Metal `llama-server` on loopback, stopped after ten idle minutes or when the app quits.
actor LocalLlmService {
    static let shared = LocalLlmService()

    enum Failure: LocalizedError {
        case missingModel
        case missingServer
        case tooLong
        case unavailable
        case startFailed(String)

        var errorDescription: String? {
            switch self {
            case .missingModel:
                return "Modèle local absent. Téléchargez LFM3 1.7B dans les réglages, puis réessayez. Le texte brut est conservé."
            case .missingServer:
                return "llama-server est introuvable. Installez-le avec « brew install llama.cpp », puis réessayez. Le texte brut est conservé."
            case .tooLong:
                return "Cette dictée est trop longue pour le traitement local. Le texte brut est conservé."
            case .unavailable:
                return "Le traitement local est momentanément indisponible. Le texte brut est conservé."
            case .startFailed(let reason):
                return "Le moteur local n’a pas pu démarrer (\(reason)). Le texte brut est conservé."
            }
        }
    }

    private struct Server {
        let process: Process
        let port: Int
        let signature: String
    }

    private var server: Server?
    private var idleTask: Task<Void, Never>?
    private var activity = 0
    private let idleTimeout: TimeInterval

    init(idleTimeout: TimeInterval = 600) { self.idleTimeout = idleTimeout }

    /// `DICTAI_LLAMA_SERVER`, then a bundled helper, then the two Homebrew locations.
    nonisolated static func locateExecutable() -> URL? {
        if let override = ProcessInfo.processInfo.environment["DICTAI_LLAMA_SERVER"], !override.isEmpty,
           FileManager.default.isExecutableFile(atPath: override) { return URL(fileURLWithPath: override) }
        if let bundled = Bundle.main.url(forAuxiliaryExecutable: "llama-server") { return bundled }
        for path in ["/opt/homebrew/bin/llama-server", "/usr/local/bin/llama-server"] where FileManager.default.isExecutableFile(atPath: path) {
            return URL(fileURLWithPath: path)
        }
        return nil
    }

    nonisolated static func shutdownSynchronously() { LocalLlmProcessRegistry.shared.terminateSynchronously() }

    func format(transcript: String, modelURL: URL, mode: LocalFormattingMode, language: String, vocabulary: [String]) async throws -> String {
        guard transcript.utf16.count <= 12_000 else { throw Failure.tooLong }
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: modelURL.path),
              attributes[.type] as? FileAttributeType == .typeRegular else { throw Failure.missingModel }
        guard let executable = Self.locateExecutable() else { throw Failure.missingServer }
        try Task.checkCancellation()

        let port = try await serverPort(executable: executable, modelURL: modelURL)
        let messages = LocalFormattingPrompt.messages(transcript: transcript, mode: mode, language: language, vocabulary: vocabulary)
        var request = URLRequest(url: URL(string: "http://127.0.0.1:\(port)/v1/chat/completions")!)
        request.httpMethod = "POST"
        request.timeoutInterval = 120
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let body: [String: Any] = [
            "messages": messages.map { ["role": $0.role, "content": $0.content] },
            "temperature": 0.1,
            "max_tokens": min(5120, max(512, transcript.count * 2)),
            "grammar": LocalFormattingPrompt.jsonTextGrammar,
            "stream": false,
        ]
        request.httpBody = try JSONSerialization.data(withJSONObject: body)

        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 120
        configuration.timeoutIntervalForResource = 180
        let http = URLSession(configuration: configuration)
        defer { http.finishTasksAndInvalidate() }
        let (data, response) = try await http.data(for: request)
        guard (response as? HTTPURLResponse).map({ (200..<300).contains($0.statusCode) }) == true,
              data.count <= 262_144 else { throw Failure.unavailable }

        struct Completion: Decodable {
            struct Choice: Decodable { struct Message: Decodable { let content: String }; let message: Message }
            let choices: [Choice]
        }
        let completion = try JSONDecoder().decode(Completion.self, from: data)
        let raw = completion.choices.first?.message.content ?? ""
        touch()
        return try LocalFormattingPrompt.extractOutput(
            rawJSON: raw, sourceTranscript: transcript,
            protectedTerms: LocalFormattingPrompt.protectedTerms(from: vocabulary))
    }

    func shutdown() async { await stop() }

    private func serverPort(executable: URL, modelURL: URL) async throws -> Int {
        let signature = executable.path + "|" + modelURL.path
        if let server, server.process.isRunning, server.signature == signature {
            touch()
            return server.port
        }
        await stop()
        let port = try Self.ephemeralPort()
        let process = Process()
        process.executableURL = executable
        process.arguments = [
            "--model", modelURL.path, "--ctx-size", "4096", "--n-gpu-layers", "99",
            "--reasoning-budget", "0", "--no-webui", "--host", "127.0.0.1", "--port", String(port),
        ]
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        do { try process.run() } catch { throw Failure.startFailed(error.localizedDescription) }
        LocalLlmProcessRegistry.shared.adopt(process)
        server = Server(process: process, port: port, signature: signature)
        touch()
        do {
            try await waitForHealth(port: port, process: process)
        } catch {
            await stop()
            throw error
        }
        return port
    }

    private func waitForHealth(port: Int, process: Process) async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 2
        let http = URLSession(configuration: configuration)
        defer { http.finishTasksAndInvalidate() }
        let url = URL(string: "http://127.0.0.1:\(port)/health")!
        for _ in 0..<300 {
            try Task.checkCancellation()
            if !process.isRunning { throw Failure.startFailed("llama-server s’est arrêté au démarrage") }
            if let (data, response) = try? await http.data(from: url),
               (response as? HTTPURLResponse).map({ (200..<300).contains($0.statusCode) }) == true, !data.isEmpty {
                return
            }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        throw Failure.startFailed("llama-server n’a pas répondu dans les 30 secondes")
    }

    private func touch() {
        activity += 1
        let token = activity
        idleTask?.cancel()
        let timeout = idleTimeout
        idleTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(max(1, timeout) * 1_000_000_000))
            guard !Task.isCancelled else { return }
            await self?.stopIfIdle(token)
        }
    }

    private func stopIfIdle(_ token: Int) async {
        guard token == activity else { return }
        await stop()
    }

    private func stop() async {
        idleTask?.cancel(); idleTask = nil
        guard let server else { return }
        self.server = nil
        if server.process.isRunning { server.process.terminate() }
        LocalLlmProcessRegistry.shared.release(server.process)
        var waited = 0
        while server.process.isRunning && waited < 100 {
            try? await Task.sleep(nanoseconds: 30_000_000)
            waited += 1
        }
        if server.process.isRunning { kill(server.process.processIdentifier, SIGKILL) }
    }

    private static func ephemeralPort() throws -> Int {
        let descriptor = socket(AF_INET, SOCK_STREAM, 0)
        guard descriptor >= 0 else { throw Failure.startFailed("port local indisponible") }
        defer { close(descriptor) }
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = 0
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bound = withUnsafePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(descriptor, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0 else { throw Failure.startFailed("impossible de réserver un port local") }
        var assigned = sockaddr_in()
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        let resolved = withUnsafeMutablePointer(to: &assigned) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(descriptor, $0, &length) }
        }
        guard resolved == 0 else { throw Failure.startFailed("port local illisible") }
        return Int(UInt16(bigEndian: assigned.sin_port))
    }
}
