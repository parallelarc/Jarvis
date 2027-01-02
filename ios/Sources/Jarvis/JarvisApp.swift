import SwiftUI

@main
struct JarvisApp: App {
    var body: some Scene {
        WindowGroup { JarvisRoot() }
        #if os(macOS)
        .defaultSize(width: 410, height: 820)
        #endif
    }
}

private struct JarvisRoot: View {
    @State private var model = Companion()
    @AppStorage("interfaceLanguage") private var language = Language.system
    @Environment(\.locale) private var systemLocale

    var body: some View {
        let words = Words(language, system: systemLocale)
        Shell(language: $language)
            .environment(model)
            .environment(\.words, words)
            .environment(\.locale, words.locale)
            .jarvisStyle()
            .onAppear {
                if CommandLine.arguments.contains("--demo") { model.showSample() }
                else { model.restore() }
            }
    }
}

private enum SectionID { case home, history, profile }

private struct Shell: View {
    @Environment(Companion.self) private var model
    @Environment(\.words) private var words
    @Environment(\.scenePhase) private var phase
    @Binding var language: Language
    @State private var selection = SectionID.home
    @State private var configuring = false

    var body: some View {
        TabView(selection: $selection) {
            Home(configure: { configuring = true }, openHistory: { selection = .history })
                .tabItem { Label(words["home"], systemImage: "eyeglasses") }.tag(SectionID.home)
            Conversations(configure: { configuring = true })
                .tabItem { Label(words["chats"], systemImage: "bubble.left.and.bubble.right") }
                .tag(SectionID.history)
            Profile(language: $language, configure: { configuring = true })
                .tabItem { Label(words["profile"], systemImage: "person.crop.circle") }.tag(SectionID.profile)
        }
        .id(model.generation)
        .onChange(of: model.generation) { _, _ in selection = .home }
        .background(Palette.canvas)
        .sheet(isPresented: $configuring) {
            ConnectionSheet(address: model.host)
                .jarvisStyle()
                .privacyCover(phase)
        }
        .task(id: phase == .active ? model.generation : nil) {
            guard phase == .active, case .connected = model.mode else { return }
            while !Task.isCancelled {
                await model.refresh()
                guard !Task.isCancelled else { return }
                if selection == .history, model.historyError != nil, model.lastCheck == nil {
                    await model.history()
                }
                if model.lastCheck == .unauthorized || model.lastCheck == .certificate { return }
                do { try await Task.sleep(for: .seconds(model.lastCheck == nil ? 15 : 30)) }
                catch { return }
            }
        }
        .privacyCover(phase)
    }
}

private extension View {
    @ViewBuilder
    func privacyCover(_ phase: ScenePhase) -> some View {
        #if os(iOS)
        overlay {
            if phase != .active {
                Palette.canvas.ignoresSafeArea().overlay { Text(verbatim: "Jarvis").font(.title.bold()) }
            }
        }
        #else
        self
        #endif
    }
}
