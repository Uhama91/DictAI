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
}
