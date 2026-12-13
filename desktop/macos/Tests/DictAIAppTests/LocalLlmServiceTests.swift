import Foundation
import Testing
import DictAICore
@testable import DictAI

@Suite(.serialized) struct LocalLlmServiceTests {
    @Test func environmentOverrideSelectsTheLlamaServerExecutable() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("dictai-llama-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let executable = directory.appendingPathComponent("llama-server")
        try Data("#!/bin/sh\nexit 0\n".utf8).write(to: executable)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: executable.path)
        setenv("DICTAI_LLAMA_SERVER", executable.path, 1)
        defer { unsetenv("DICTAI_LLAMA_SERVER") }
        #expect(LocalLlmService.locateExecutable()?.path == executable.path)
    }

    @Test func missingModelIsAnActionableFrenchErrorWithoutLaunchingTheServer() async {
        let service = LocalLlmService(idleTimeout: 1)
        do {
            _ = try await service.format(transcript: "Bonjour", modelURL: URL(fileURLWithPath: "/nonexistent/LFM3.gguf"),
                                         mode: .cleanup, language: "fr", vocabulary: [])
            Issue.record("Un modèle absent a été accepté.")
        } catch {
            #expect(error.localizedDescription.contains("Modèle local absent"))
            #expect(error.localizedDescription.contains("Le texte brut est conservé"))
        }
        await service.shutdown()
    }

    @Test func formatBuildsCompletionsPayloadAndParsesStrictJsonResponse() async throws {
        let fixture = try makeServerFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let launchCounter = fixture.directory.appendingPathComponent("launches.txt")
        try Data("#!/bin/sh\necho 1 >> '\(launchCounter.path)'\nexec /bin/sleep 30\n".utf8).write(to: fixture.executable)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: fixture.executable.path)

        setenv("DICTAI_LLAMA_SERVER", fixture.executable.path, 1)
        defer { unsetenv("DICTAI_LLAMA_SERVER") }

        let state = StubServerState()
        state.healthFailuresBeforeReady = 1
        state.completionResponses = [
            (200, Data(#"{"choices":[{"message":{"content":"{\"text\": \"Bonjour Marie, peux-tu valider le budget DictAI ?\"}"}}]}"#.utf8))
        ]
        let service = makeService(state: state)

        let result = try await service.format(
            transcript: "bonjour marie peux tu valider le budget dictai",
            modelURL: fixture.modelURL,
            mode: .email,
            language: "fr",
            vocabulary: ["dictai => DictAI"]
        )
        #expect(result == "Bonjour Marie, peux-tu valider le budget DictAI ?")
        let recorded = try #require(state.capturedCompletionBodies.first)
        let json = try #require(try JSONSerialization.jsonObject(with: recorded) as? [String: Any])
        let messages = try #require(json["messages"] as? [[String: String]])
        #expect(messages.count == 4)
        #expect(messages[0]["role"] == "system")
        #expect(messages[1]["role"] == "user")
        #expect(messages[2]["role"] == "assistant")
        #expect(messages[3]["role"] == "user")
        #expect(messages[3]["content"]?.contains("<transcript>\nbonjour marie peux tu valider le budget dictai\n</transcript>") == true)
        #expect((json["temperature"] as? Double) == 0.0)
        #expect((json["repeat_penalty"] as? Double) == 1.0)
        #expect((json["grammar"] as? String) == LocalFormattingPrompt.jsonTextGrammar)
        #expect((json["stream"] as? Bool) == false)
        let templateKwargs = try #require(json["chat_template_kwargs"] as? [String: Bool])
        #expect(templateKwargs["enable_thinking"] == false)

        for _ in 0..<50 where !FileManager.default.fileExists(atPath: launchCounter.path) {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        let launches = try String(contentsOf: launchCounter, encoding: .utf8).split(separator: "\n").count
        #expect(launches == 1)
        await service.shutdown()
    }

    @Test func concurrentCallersShareSingleStartupAndWaitForHealthReady() async throws {
        let fixture = try makeServerFixture()
        let launchCounter = fixture.directory.appendingPathComponent("launches.txt")
        try Data("#!/bin/sh\necho 1 >> '\(launchCounter.path)'\nexec /bin/sleep 30\n".utf8).write(to: fixture.executable)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: fixture.executable.path)

        setenv("DICTAI_LLAMA_SERVER", fixture.executable.path, 1)
        defer { unsetenv("DICTAI_LLAMA_SERVER") }

        let state = StubServerState()
        state.healthFailuresBeforeReady = 3
        state.completionResponses = [
            (200, Data(#"{"choices":[{"message":{"content":"{\"text\": \"Premier texte.\"}"}}]}"#.utf8)),
            (200, Data(#"{"choices":[{"message":{"content":"{\"text\": \"Second texte.\"}"}}]}"#.utf8)),
        ]
        let service = makeService(state: state)

        async let first = service.format(transcript: "premier texte", modelURL: fixture.modelURL, mode: .cleanup, language: "fr", vocabulary: [])
        async let second = service.format(transcript: "second texte", modelURL: fixture.modelURL, mode: .cleanup, language: "fr", vocabulary: [])
        let (out1, out2) = try await (first, second)

        #expect(Set([out1, out2]) == Set(["Premier texte.", "Second texte."]))
        #expect(state.completionBeforeHealthReady == false)
        #expect(state.healthReadyCount == 1)
        for _ in 0..<50 where !FileManager.default.fileExists(atPath: launchCounter.path) {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        let launches = try String(contentsOf: launchCounter, encoding: .utf8).split(separator: "\n").count
        #expect(launches == 1)
        await service.shutdown()
    }

    @Test func errorMappingHandlesTooLongHttp500OversizedInvalidJsonAndEarlyExit() async throws {
        let fixture = try makeServerFixture()
        setenv("DICTAI_LLAMA_SERVER", fixture.executable.path, 1)
        defer { unsetenv("DICTAI_LLAMA_SERVER") }

        let state = StubServerState()
        let service = makeService(state: state)

        // 1. Dictation > 12_000 UTF-16 code units -> tooLong without spawning server
        let longText = String(repeating: "a", count: 12_001)
        do {
            _ = try await service.format(transcript: longText, modelURL: fixture.modelURL, mode: .cleanup, language: "fr", vocabulary: [])
            Issue.record("Une dictée trop longue a été acceptée.")
        } catch {
            #expect(error.localizedDescription.contains("trop longue"))
        }

        // 2. HTTP 500 -> Failure.unavailable
        // 3. Oversized response (> 262_144 bytes) -> Failure.unavailable
        // 4. <think> leakage -> DataError.invalid from LocalFormattingPrompt.extractOutput
        state.completionResponses = [
            (500, Data("{\"error\":\"boom\"}".utf8)),
            (200, Data(repeating: UInt8(ascii: "x"), count: 262_145)),
            (200, Data(#"{"choices":[{"message":{"content":"{\"text\": \"<think>oops</think>Bonjour\"}"}}]}"#.utf8)),
        ]

        for _ in 0..<2 {
            do {
                _ = try await service.format(transcript: "bonjour", modelURL: fixture.modelURL, mode: .cleanup, language: "fr", vocabulary: [])
                Issue.record("Une réponse erreur/oversize a été acceptée.")
            } catch {
                #expect(error.localizedDescription.contains("momentanément indisponible"))
            }
        }

        do {
            _ = try await service.format(transcript: "bonjour", modelURL: fixture.modelURL, mode: .cleanup, language: "fr", vocabulary: [])
            Issue.record("Une fuite <think> a été acceptée.")
        } catch {
            #expect(error.localizedDescription.contains("inexploitable"))
        }
        await service.shutdown()

        // 5. Server process exits immediately during startup -> Failure.startFailed
        let crashExec = fixture.directory.appendingPathComponent("crash-server")
        try Data("#!/bin/sh\nexit 1\n".utf8).write(to: crashExec)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: crashExec.path)
        setenv("DICTAI_LLAMA_SERVER", crashExec.path, 1)
        let crashState = StubServerState()
        crashState.healthFailuresBeforeReady = 100
        let crashService = makeService(state: crashState)
        do {
            _ = try await crashService.format(transcript: "bonjour", modelURL: fixture.modelURL, mode: .cleanup, language: "fr", vocabulary: [])
            Issue.record("Un serveur arrêté au démarrage a été accepté.")
        } catch {
            #expect(error.localizedDescription.contains("arrêté au démarrage"))
        }
        await crashService.shutdown()
    }

    @Test func serverArgumentsEnableFlashAttentionBatch512AndPrefixCacheReuse() {
        let args = LocalLlmService.serverArguments(modelPath: "/tmp/lfm3.gguf", port: 8123)
        func value(after flag: String) -> String? {
            guard let index = args.firstIndex(of: flag), index + 1 < args.count else { return nil }
            return args[index + 1]
        }
        #expect(value(after: "--model") == "/tmp/lfm3.gguf")
        #expect(value(after: "--ctx-size") == "4096")
        #expect(value(after: "--batch-size") == "512")
        #expect(value(after: "--ubatch-size") == "512")
        #expect(value(after: "--flash-attn") == "on")
        #expect(value(after: "--cache-reuse") == "128")
        #expect(value(after: "--reasoning") == "off")
        #expect(value(after: "--reasoning-budget") == "0")
        #expect(value(after: "--port") == "8123")
    }

    @Test func warmPrestartsServerOnceAndSubsequentFormatReusesIt() async throws {
        let fixture = try makeServerFixture()
        defer { try? FileManager.default.removeItem(at: fixture.directory) }
        let launchCounter = fixture.directory.appendingPathComponent("launches.txt")
        try Data("#!/bin/sh\necho 1 >> '\(launchCounter.path)'\nexec /bin/sleep 30\n".utf8).write(to: fixture.executable)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: fixture.executable.path)

        setenv("DICTAI_LLAMA_SERVER", fixture.executable.path, 1)
        defer { unsetenv("DICTAI_LLAMA_SERVER") }

        let state = StubServerState()
        state.healthFailuresBeforeReady = 1
        state.completionResponses = [
            (200, Data(#"{"choices":[{"message":{"content":"{\"text\": \"Texte préchauffé.\"}"}}]}"#.utf8))
        ]
        let service = makeService(state: state)

        await service.warm(modelURL: fixture.modelURL)
        #expect(state.isHealthy == true)
        #expect(state.healthReadyCount == 1)

        let result = try await service.format(
            transcript: "texte prechauffe",
            modelURL: fixture.modelURL,
            mode: .cleanup,
            language: "fr",
            vocabulary: []
        )
        #expect(result == "Texte préchauffé.")
        for _ in 0..<50 where !FileManager.default.fileExists(atPath: launchCounter.path) {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        let launches = try String(contentsOf: launchCounter, encoding: .utf8).split(separator: "\n").count
        #expect(launches == 1)
        await service.shutdown()
    }

    private func makeServerFixture(script: String = "#!/bin/sh\nexec /bin/sleep 30\n") throws -> (directory: URL, executable: URL, modelURL: URL) {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("dictai-llm-test-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let executable = directory.appendingPathComponent("llama-server")
        try Data(script.utf8).write(to: executable)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: executable.path)
        let modelURL = directory.appendingPathComponent("model.gguf")
        try Data("gguf".utf8).write(to: modelURL)
        return (directory, executable, modelURL)
    }

    private func makeService(state: StubServerState) -> LocalLlmService {
        StubLlamaURLProtocol.setState(state)
        return LocalLlmService(idleTimeout: 10) { timeout in
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = timeout
            configuration.protocolClasses = [StubLlamaURLProtocol.self]
            return URLSession(configuration: configuration)
        }
    }
}

private final class StubServerState: @unchecked Sendable {
    private let lock = NSLock()
    var healthFailuresBeforeReady = 0
    var healthReadyCount = 0
    var isHealthy = false
    var completionBeforeHealthReady = false
    var completionResponses: [(status: Int, data: Data)] = []
    var capturedCompletionBodies: [Data] = []

    func nextHealthResponse() -> (status: Int, data: Data) {
        lock.lock()
        defer { lock.unlock() }
        if healthFailuresBeforeReady > 0 {
            healthFailuresBeforeReady -= 1
            return (503, Data())
        }
        if !isHealthy {
            isHealthy = true
            healthReadyCount += 1
        }
        return (200, Data("{\"status\":\"ok\"}".utf8))
    }

    func nextCompletionResponse(body: Data?) -> (status: Int, data: Data) {
        lock.lock()
        defer { lock.unlock() }
        if !isHealthy { completionBeforeHealthReady = true }
        if let body { capturedCompletionBodies.append(body) }
        if completionResponses.isEmpty {
            return (500, Data("{\"error\":\"no stub\"}".utf8))
        }
        return completionResponses.removeFirst()
    }
}

private final class StubLlamaURLProtocol: URLProtocol {
    private static let lock = NSLock()
    private static var currentState = StubServerState()

    static func setState(_ state: StubServerState) {
        lock.lock(); currentState = state; lock.unlock()
    }

    private static var state: StubServerState {
        lock.lock(); defer { lock.unlock() }; return currentState
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let path = request.url?.path ?? ""
        let outcome: (status: Int, data: Data)
        if path == "/health" {
            outcome = Self.state.nextHealthResponse()
        } else if path == "/v1/chat/completions" {
            outcome = Self.state.nextCompletionResponse(body: Self.readBody(from: request))
        } else {
            outcome = (404, Data())
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: outcome.status, httpVersion: "HTTP/1.1",
                                       headerFields: ["Content-Type": "application/json"])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: outcome.data)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}

    private static func readBody(from request: URLRequest) -> Data? {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return nil }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 4096)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count <= 0 { break }
            data.append(buffer, count: count)
        }
        return data
    }
}
