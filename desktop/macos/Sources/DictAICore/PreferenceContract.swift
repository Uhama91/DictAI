import Foundation

public enum PreferenceContract {
    private static let booleanKeys: Set<String> = ["trailing_space", "show_transcript", "light_text_cleanup"]
    // Legacy cloud values (`formatting_engine=cloud`, `cloud_cleanup_model`) are never written again;
    // inbound sync still tolerates them through the forward-compatibility path below.
    private static let values: [String: Set<String>] = [
        "dictation_language": ["fr", "en"], "number_style": ["DIGITS", "WORDS", "UNCHANGED"],
        "theme_mode": ["system", "light", "dark"], "formatting_engine": ["off", "local"],
        "trailing_space": ["true", "false"], "show_transcript": ["true", "false"], "light_text_cleanup": ["true", "false"]
    ]
    private static let prefNameRegex = try! NSRegularExpression(pattern: #"^[a-z][a-z0-9_]{0,63}\z"#)
    private static let vocabKeyRegex = try! NSRegularExpression(pattern: #"^vocab:([0-9a-f]{64})(?::duplicate:([0-9a-f]{64}):(0|[1-9][0-9]{0,3}))?$"#)

    public static func validate(key: String, value: String?) throws {
        try validate(key: key, value: value, allowForwardCompatPrefs: false)
    }

    public static func isForbiddenSecretKey(_ name: String) -> Bool {
        let lower = name.lowercased()
        let forbidden = ["key", "token", "secret", "password", "credential", "auth", "cookie", "session"]
        return forbidden.contains(where: { lower.contains($0) })
    }

    public static func validateIncoming(key: String, value: String?) throws {
        try validate(key: key, value: value, allowForwardCompatPrefs: true)
    }

    private static func validate(key: String, value: String?, allowForwardCompatPrefs: Bool) throws {
        if key.hasPrefix("pref:") {
            let name = String(key.dropFirst(5))
            if allowForwardCompatPrefs {
                try require(prefNameRegex.firstMatch(in: name, range: NSRange(name.startIndex..., in: name)) != nil, "Nom de préférence distant invalide.")
                try require(!isForbiddenSecretKey(name), "Préférence secrète non autorisée en synchronisation.")
            }
            if name == "selected_format" {
                if let value {
                    if allowForwardCompatPrefs {
                        // Legacy ids (`cleanup`, `corrected`, custom UUIDs) merge safely and resolve to Normal.
                        try require(["normal", "list", "email", "cleanup", "corrected"].contains(value) || isUUID(value), "Format sélectionné invalide.")
                    } else {
                        try require(["normal", "list", "email"].contains(value), "Format sélectionné invalide.")
                    }
                }
            } else if let allowed = values[name] {
                if let value {
                    if !allowForwardCompatPrefs || booleanKeys.contains(name) {
                        try require(allowed.contains(value), "Valeur de préférence incompatible avec Android.")
                    } else {
                        try require(!value.isEmpty && value.utf16.count <= 256, "Valeur de préférence distante invalide.")
                        try require(!value.unicodeScalars.contains(where: { $0.value < 32 }), "Caractère de contrôle interdit dans la préférence.")
                    }
                }
            } else {
                guard allowForwardCompatPrefs else { throw DataError.invalid("Préférence non prise en charge par Android.") }
                if let value {
                    try require(value.utf16.count <= 256, "Valeur de préférence distante trop volumineuse.")
                    try require(!value.unicodeScalars.contains(where: { $0.value < 32 }), "Caractère de contrôle interdit dans la préférence.")
                }
            }
        } else if key.hasPrefix("vocab:") {
            guard let match = vocabKeyRegex.firstMatch(in: key, range: NSRange(key.startIndex..., in: key)) else { throw DataError.invalid("Identifiant de vocabulaire invalide.") }
            if let value {
                try require(!value.isEmpty && value == value.trimmingCharacters(in: .whitespacesAndNewlines) && !value.contains("\n") && !value.contains("\r"), "Entrée de vocabulaire invalide.")
                let hash = (key as NSString).substring(with: match.range(at: 1))
                try require(Vocabulary.key(value) == "vocab:" + hash, "Le vocabulaire ne correspond pas à son identifiant.")
                if match.range(at: 2).location != NSNotFound {
                    try require((key as NSString).substring(with: match.range(at: 2)) == Vocabulary.hash(value), "Doublon de vocabulaire incohérent.")
                }
            }
        } else if key.hasPrefix("format:") {
            try require(isUUID(String(key.dropFirst(7))), "Identifiant de format invalide.")
            if let value {
                let item = try JSONDecoder().decode([String: String].self, from: Data(value.utf8))
                guard Set(item.keys) == Set(["name", "instructions"]), let name = item["name"], let instructions = item["instructions"] else { throw DataError.invalid("Format personnel invalide.") }
                try require(!name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && name.utf16.count <= 60, "Le nom du format doit contenir entre 1 et 60 caractères UTF-16.")
                try require(!instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && instructions.utf16.count <= 4000, "Les consignes du format doivent contenir entre 1 et 4 000 caractères UTF-16.")
                try require(value == "{\"name\":\(Wire.quote(name)),\"instructions\":\(Wire.quote(instructions))}", "Encodage de format incompatible avec Android.")
            }
        } else { throw DataError.invalid("Clé de synchronisation inconnue.") }
    }
}

public enum TextLimit {
    /// Mirrors Kotlin Char.isWhitespace / trimEnd, preserving leading spaces.
    public static func trimEnd(_ text: String) -> String {
        var result = text
        while let scalar = result.unicodeScalars.last {
            let category = scalar.properties.generalCategory
            guard category == .spaceSeparator || category == .lineSeparator || category == .paragraphSeparator || (9...13).contains(scalar.value) || (28...31).contains(scalar.value) else { break }
            result.unicodeScalars.removeLast()
        }
        return result
    }
    /// Android limits are UTF-16 code units, not Swift extended grapheme clusters.
    public static func prefix(_ text: String, utf16 limit: Int) -> String {
        var result = ""; var count = 0
        for scalar in text.unicodeScalars {
            let size = scalar.value > 0xffff ? 2 : 1
            if count + size > limit { break }
            result.unicodeScalars.append(scalar); count += size
        }
        return result
    }
}
