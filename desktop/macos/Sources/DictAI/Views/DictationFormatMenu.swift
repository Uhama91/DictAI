import SwiftUI
import DictAICore

/// One-shot format selector in the floating panel: Normal, Liste à puces or Mail for the next dictation only.
struct DictationFormatMenu: View {
    @ObservedObject var model: AppModel
    var body: some View {
        Menu {
            ForEach(LocalFormattingMode.builtIns) { mode in
                Button { _ = model.selectFormatMode(mode) } label: {
                    if mode.id == model.activeFormatMode.id { Label(mode.name, systemImage: "checkmark") }
                    else { Text(mode.name) }
                }
            }
        } label: {
            Label(model.activeFormatMode.name, systemImage: "text.alignleft")
                .font(.system(size: 11))
        }.fixedSize().menuStyle(.borderlessButton)
            .help("Format de la prochaine dictée, puis retour automatique en Normal.")
    }
}
