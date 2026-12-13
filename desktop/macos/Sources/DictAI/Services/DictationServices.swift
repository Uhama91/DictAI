import Foundation
import DictAICore

@MainActor protocol SpeechCapturing: AnyObject {
    var onText: ((String) -> Void)? { get set }
    var onLevel: ((Float) -> Void)? { get set }
    var onFinish: ((String?) -> Void)? { get set }
    func start(language: String, vocabulary: [String]) async throws
    func stop()
    func cancel()
}

@MainActor protocol TextDelivering: AnyObject {
    var available: Bool { get }
    var targetName: String { get }
    var issue: String? { get }
    func capture()
    func prepareForInsertion()
    func insert(_ text: String) async throws -> String
    func copy(_ text: String)
}
extension TextDelivering {
    var issue: String? { nil }
    func prepareForInsertion() {}
}

@MainActor protocol OverlayPresenting: AnyObject {
    func show(focus: Bool)
    func hide()
}
extension OverlayPresenting {
    func show() { show(focus: false) }
}

@MainActor protocol DictationCleaning {
    func process(_ text: String, preferences: [String: String], vocabulary: [String]) async throws -> String
}

struct LiveDictationCleaner: DictationCleaning {
    var modelURL: () -> URL? = { LocalModelLocation.installedURL() }
    var localFormat: (String, URL, LocalFormattingMode, String, [String]) async throws -> String = { text, model, mode, language, vocabulary in
        try await LocalLlmService.shared.format(transcript: text, modelURL: model, mode: mode, language: language, vocabulary: vocabulary)
    }
    func process(_ text: String, preferences: [String: String], vocabulary: [String]) async throws -> String {
        let language = preferences["pref:dictation_language"] ?? "fr"
        let mode = LocalFormattingMode.resolve(id: preferences["pref:selected_format"], in: preferences)
        // Normal is ASR + vocabulary only: never call a language model, local or cloud.
        if mode.id == "normal" { return text }
        guard let model = modelURL() else { throw LocalLlmService.Failure.missingModel }
        return try await localFormat(text, model, mode, language, vocabulary)
    }
}
