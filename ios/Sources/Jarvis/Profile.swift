import SwiftUI

struct Profile: View {
    @Environment(Companion.self) private var model
    @Environment(\.words) private var words
    @Binding var language: Language
    let configure: () -> Void
    @State private var confirm = false
    @State private var issue: ConnectorError?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack {
                    Text(words["profile"]).font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                    Spacer()
                    if model.mode == .sample { SampleBadge() }
                }
                VStack(alignment: .leading, spacing: 14) {
                    Label(words["language"], systemImage: "globe").font(.headline)
                    Picker(words["language"], selection: $language) {
                        Text(words["language.system"]).tag(Language.system)
                        Text(verbatim: "简体中文").tag(Language.chinese)
                        Text(verbatim: "English").tag(Language.english)
                    }
                    .pickerStyle(.segmented)
                    .labelsHidden()
                }.panel()

                VStack(alignment: .leading, spacing: 14) {
                    Label(words["connector"], systemImage: "network").font(.headline)
                    switch model.mode {
                    case .setup:
                        Text(words["setup.body"]).foregroundStyle(Palette.secondary)
                        Button(words["setup.connect"], action: configure).buttonStyle(PrimaryAction())
                        Button(words["demo.start"]) { model.showSample() }
                    case .sample:
                        Text(words["demoNote"]).foregroundStyle(Palette.secondary)
                        Button(words["demo.stop"]) { try? model.disconnect() }.buttonStyle(PrimaryAction())
                    case .connected(let url):
                        Text(verbatim: url.absoluteString).privacySensitive().font(.body.monospaced()).textSelection(.enabled)
                        if let issue = model.lastCheck ?? issue { Problem(issue: issue) }
                        Button(words[model.checking ? "checking" : "settings.test"]) {
                            Task { await model.refresh() }
                        }.disabled(model.checking)
                        if let checked = model.checkedAt {
                            HStack {
                                Text(words["lastUpdate"])
                                Text(checked, style: .time)
                            }.font(.footnote).foregroundStyle(Palette.secondary)
                        }
                        Divider()
                        Button(words["settings.edit"], action: configure)
                        Button(words["settings.forget"], role: .destructive) { confirm = true }
                    }
                }.panel()
                Text(words["settings.privacy"]).font(.footnote).foregroundStyle(Palette.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(20)
            .frame(maxWidth: 620)
            .frame(maxWidth: .infinity)
        }
        .background(Palette.canvas)
        .confirmationDialog(words["settings.forget.title"], isPresented: $confirm, titleVisibility: .visible) {
            Button(words["settings.forget"], role: .destructive) {
                do { try model.disconnect() } catch { issue = .describe(error) }
            }
            Button(words["cancel"], role: .cancel) {}
        } message: {
            Text(words["settings.forget.body"])
        }
    }
}

struct ConnectionSheet: View {
    @Environment(Companion.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.words) private var words
    @State private var address: String
    @State private var token = ""
    @State private var issue: ConnectorError?
    @State private var attempt: Task<Void, Never>?

    init(address: String) { _address = State(initialValue: address) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack {
                    Text(words["setup.connect"]).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                    Spacer()
                    Button(words["cancel"]) { attempt?.cancel(); dismiss() }
                }
                VStack(alignment: .leading, spacing: 9) {
                    Text(words["settings.address"]).font(.subheadline.weight(.medium))
                    TextField("https://jarvis.example.org:18770", text: $address).privacySensitive()
                        .textFieldStyle(.plain).autocorrectionDisabled()
                        .accessibilityLabel(words["settings.address"])
                        #if os(iOS)
                        .keyboardType(.URL).textInputAutocapitalization(.never)
                        #endif
                        .padding(14).background(Palette.raised, in: RoundedRectangle(cornerRadius: 12))
                    Text(words["settings.token"]).font(.subheadline.weight(.medium)).padding(.top, 6)
                    SecureField(words["settings.token.prompt"], text: $token)
                        .textFieldStyle(.plain).autocorrectionDisabled()
                        .accessibilityLabel(words["settings.token"])
                        #if os(iOS)
                        .textInputAutocapitalization(.never)
                        #endif
                        .padding(14).background(Palette.raised, in: RoundedRectangle(cornerRadius: 12))
                }
                .disabled(model.connecting)
                Text(words["settings.help"]).font(.callout).foregroundStyle(Palette.secondary)
                if let issue { Problem(issue: issue) }
                Button(words[model.connecting ? "checking" : "settings.save"]) {
                    issue = nil
                    attempt = Task {
                        do {
                            try await model.connect(address: address, token: token)
                            token = ""
                            dismiss()
                        } catch {
                            if !Task.isCancelled { issue = .describe(error) }
                        }
                    }
                }
                .buttonStyle(PrimaryAction())
                .disabled(model.connecting || address.isEmpty || token.isEmpty)
            }
            .padding(24).frame(maxWidth: .infinity)
        }
        .background(Palette.canvas)
        .onDisappear { attempt?.cancel(); token = "" }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 490)
        #endif
    }
}
