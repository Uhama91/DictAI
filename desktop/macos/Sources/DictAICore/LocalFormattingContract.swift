import Foundation

/// Pinned local model metadata. The weights are downloaded explicitly by the user and never embedded in the app.
public struct LocalLlmModelArtifact: Sendable, Equatable {
    public let fileName: String
    public let expectedSizeBytes: Int64
    public let sha256: String
    public let downloadURL: URL
    public init(fileName: String, expectedSizeBytes: Int64, sha256: String, downloadURL: URL) {
        self.fileName = fileName; self.expectedSizeBytes = expectedSizeBytes; self.sha256 = sha256; self.downloadURL = downloadURL
    }
    /// `dictai-lfm2.5-350m-v5-q4_0.gguf`, revision `3624c7ab…`, benchmark-verified size and SHA-256.
    public static let lfm3 = LocalLlmModelArtifact(
        fileName: "dictai-lfm2.5-350m-v5-q4_0.gguf",
        expectedSizeBytes: 219_312_832,
        sha256: "e671f12cb40e2dacb51e40df32ede4ac413770b0f08928dd583b3d5c481c7be8",
        downloadURL: URL(string: "https://huggingface.co/Uhama/dictai-lfm2.5-350m-gguf/resolve/3624c7ab0ad3b4226b206ea0cbc9066a64afa1bd/dictai-lfm2.5-350m-v5-q4_0.gguf")!
    )
    /// Optional specialist `dictai-lfm2.5-1.2b-meeting-q4_0.gguf`, revision `4780b04d…`,
    /// loaded only on demand for long meetings (never simultaneously with the 350M in RAM).
    public static let meeting12b = LocalLlmModelArtifact(
        fileName: "dictai-lfm2.5-1.2b-meeting-q4_0.gguf",
        expectedSizeBytes: 695_755_424,
        sha256: "edc06e0acd8d50469afec240ba24c0f3de8193b4e008913eb4fe6cd638e7e699",
        downloadURL: URL(string: "https://huggingface.co/Uhama/dictai-lfm2.5-1.2b-meeting-gguf/resolve/4780b04d9fc537abb4cbbf71cf4018b632385f17/dictai-lfm2.5-1.2b-meeting-q4_0.gguf")!
    )
}

/// The three on-device formats. `normal` is ASR + vocabulary only (zero LLM); `list` and `email` are formatted by the local DictAI LFM2.5 350M.
public struct LocalFormattingMode: Identifiable, Sendable, Equatable {
    public let id: String
    public let name: String
    public let instructions: String
    public let isBuiltIn: Bool
    public init(id: String, name: String, instructions: String, isBuiltIn: Bool) {
        self.id = id; self.name = name; self.instructions = instructions; self.isBuiltIn = isBuiltIn
    }
    public static let normal = LocalFormattingMode(id: "normal", name: "Normal", instructions: "", isBuiltIn: true)
    public static let list = LocalFormattingMode(id: "list", name: "Liste à puces", instructions: "Organise les éléments dictés en liste à puces commençant par « • », une puce par élément distinct, sans inventer d’élément ni ajouter de titre.", isBuiltIn: true)
    public static let email = LocalFormattingMode(id: "email", name: "Mail", instructions: "Mets en forme en e-mail structuré (salutation, paragraphes par idée, formule de politesse uniquement si présente dans la dictée), sans inventer de destinataire, d’expéditeur, d’objet ni de signature.", isBuiltIn: true)
    public static let builtIns: [LocalFormattingMode] = [normal, list, email]

    public static func all(from document: SyncDocument) -> [LocalFormattingMode] { all(from: document.values) }

    /// Exactly the three built-in modes; legacy `format:<uuid>` entries are ignored.
    public static func all(from values: [String: String]) -> [LocalFormattingMode] { builtIns }

    public static func resolve(id: String?, in document: SyncDocument) -> LocalFormattingMode { resolve(id: id, in: document.values) }

    /// Matching built-in, otherwise `.normal` (legacy `cleanup`, `corrected`, custom and unknown ids).
    public static func resolve(id: String?, in values: [String: String]) -> LocalFormattingMode {
        guard let id, let match = builtIns.first(where: { $0.id == id }) else { return normal }
        return match
    }
}

public struct LocalPromptMessage: Sendable, Equatable {
    public let role: String
    public let content: String
    public init(role: String, content: String) { self.role = role; self.content = content }
}

/// DictAI LFM2.5 ultra-short prompt, strict GBNF JSON grammar and anti-leakage output extractor (including zero-HTML guard).
/// Used only for Liste à puces and Mail; Normal never reaches the LLM.
public enum LocalFormattingPrompt {
    /// Forces exactly `{"text": "<string>"}` on the llama-server sampler while permitting standard JSON whitespace around `:`.
    public static let jsonTextGrammar = #"""
    root ::= "{" ws "\"text\"" ws ":" ws "\"" chars "\"" ws "}"
    ws ::= [ \t\n]*
    chars ::= char*
    char ::= [^"\\\x00-\x1F] | "\\" (["\\/bfnrt] | "u" hex hex hex hex)
    hex ::= [0-9a-fA-F]
    """#

    private static let htmlTagPattern = try! NSRegularExpression(
        pattern: #"<\s*/?\s*(?:p|br|div|span|ul|ol|li|b|i|strong|em|h[1-6]|html|body)\b"#,
        options: [.caseInsensitive]
    )

    /// System + the real, sanitized `<transcript>` envelope (exactly 2 messages).
    public static func messages(transcript: String, mode: LocalFormattingMode, language: String, vocabulary: [String]) -> [LocalPromptMessage] {
        let terms = protectedTerms(from: vocabulary)
        return [
            LocalPromptMessage(role: "system", content: systemPrompt(mode: mode, language: language, protectedTerms: terms)),
            LocalPromptMessage(role: "user", content: envelope(transcript)),
        ]
    }

    /// Vocabulary lines are untrusted too: only the expected spelling (`droite` of `x => droite`) is protected.
    public static func protectedTerms(from vocabulary: [String]) -> [String] {
        var seen = Set<String>(); var terms: [String] = []
        for line in vocabulary {
            let parts = line.components(separatedBy: "=>")
            let raw = (parts.count > 1 ? parts.last : parts.first) ?? ""
            let term = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !term.isEmpty, seen.insert(term).inserted else { continue }
            terms.append(term)
            if terms.count == 100 { break }
        }
        return terms
    }

    /// Accepts only a strict `{"text": string}` object, never a raw answer, and keeps every protected term.
    public static func extractOutput(rawJSON: String, sourceTranscript: String, protectedTerms: [String]) throws -> String {
        let raw = rawJSON.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty, let data = raw.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              object.count == 1, let value = object["text"] as? String else {
            throw DataError.invalid("Réponse du modèle local invalide. Le texte brut est conservé.")
        }
        let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasHTML = htmlTagPattern.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) != nil
        guard !text.isEmpty, !text.contains("<|"), !text.contains("<think>"), !text.contains("</think>"), !hasHTML else {
            throw DataError.invalid("Le modèle local a produit une réponse inexploitable. Le texte brut est conservé.")
        }
        for term in protectedTerms {
            let clean = term.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !clean.isEmpty, count(of: clean, in: text) < count(of: clean, in: sourceTranscript) else { continue }
            throw DataError.invalid("Le modèle local a perdu « \(clean) ». Le texte brut est conservé.")
        }
        return text
    }

    private static func systemPrompt(mode: LocalFormattingMode, language: String, protectedTerms: [String]) -> String {
        var prompt = modePrompt(mode)
        if !protectedTerms.isEmpty {
            prompt += "\nTermes protégés : " + protectedTerms.map(sanitize).joined(separator: ", ")
        }
        return prompt
    }

    private static func modePrompt(_ mode: LocalFormattingMode) -> String {
        switch mode.id {
        case "list":
            return "DictAI mode=list. Formate la dictée en liste à puces « • » dans un JSON {\"text\":\"...\"}."
        case "email":
            return "DictAI mode=email. Formate la dictée en e-mail structuré dans un JSON {\"text\":\"...\"}."
        default:
            return "DictAI mode=normal. Formate la dictée dans un JSON {\"text\":\"...\"}."
        }
    }

    private static func envelope(_ transcript: String) -> String { "<transcript>\n" + sanitize(transcript) + "\n</transcript>" }

    private static func sanitize(_ value: String) -> String {
        var result = value
            .replacingOccurrences(of: "<|", with: "< |")
            .replacingOccurrences(of: "</transcript>", with: "< /transcript>", options: .caseInsensitive)
            .replacingOccurrences(of: "<transcript>", with: "< transcript>", options: .caseInsensitive)
        result = result.replacingOccurrences(of: "\u{0000}", with: " ")
        return result
    }

    private static func count(of needle: String, in haystack: String) -> Int {
        guard !needle.isEmpty else { return 0 }
        return haystack.components(separatedBy: needle).count - 1
    }
}
