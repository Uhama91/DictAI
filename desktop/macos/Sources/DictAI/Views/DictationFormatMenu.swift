import SwiftUI
import DictAICore

/// Quick format selector shown in the floating panel as soon as a local or cloud engine is active.
struct DictationFormatMenu: View {
    @ObservedObject var library: LibraryStore
    private var modes: [LocalFormattingMode] { LocalFormattingMode.all(from: library.document) }
    private var selected: LocalFormattingMode { LocalFormattingMode.resolve(id: library.preference("selected_format", default: "cleanup"), in: library.document) }
    private var enabled: Bool { library.preference("formatting_engine", default: "off") != "off" }
    var body: some View {
        Menu {
            if !enabled {
                Text("Activez le traitement IA dans les réglages pour choisir un format.")
            }
            ForEach(modes) { mode in
                Button { library.setPreference("selected_format", mode.id) } label: {
                    if mode.id == selected.id { Label(mode.name, systemImage: "checkmark") }
                    else { Text(mode.name) }
                }.disabled(!enabled)
            }
        } label: {
            Label(enabled ? selected.name : "Texte brut", systemImage: "text.alignleft")
                .font(.system(size: 11))
        }.fixedSize().menuStyle(.borderlessButton)
            .help(enabled ? "Format appliqué lors du traitement IA." : "Texte brut : aucun traitement IA.")
    }
}
