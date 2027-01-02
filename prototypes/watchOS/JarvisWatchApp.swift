#if os(watchOS)
import Foundation
import SwiftUI
import WatchKit

private enum DisplayLanguage: String {
    case system, zh, en

    func text(_ zh: String, _ en: String, locale: Locale) -> String {
        let chinese = self == .zh || (self == .system && locale.language.languageCode?.identifier == "zh")
        return chinese ? zh : en
    }
}

/// Complete standalone watchOS SwiftUI client for Jarvis (`jarvisd`).
/// Supports tap & Apple Watch Double-Tap (`.handGestureShortcut(.primaryAction)`),
/// fires wrist haptics only after `jarvisd` confirms the glasses microphone is actively recording,
/// and provides a secondary Cancel / Stop button.
@main
struct JarvisWatchApp: App {
    var body: some Scene {
        WindowGroup {
            JarvisWatchView()
        }
    }
}

@MainActor
final class JarvisWatchController: ObservableObject {
    @Published var serverUrl: String = UserDefaults.standard.string(forKey: "jarvis_url") ?? "http://192.168.1.16:18768"
    @Published var token: String = UserDefaults.standard.string(forKey: "jarvis_token") ?? ""
    @Published var phase: String = "idle"
    @Published var glassesConnected: Bool = false
    @Published var battery: Int? = nil
    @Published var recordingSec: Double = 0
    @Published var busy: Bool = false
    enum Notice {
        case ready, failed, needsToken, active, error(String)
    }
    @Published private(set) var notice: Notice = .ready

    private var pollTask: Task<Void, Never>?

    func startPolling() {
        pollTask?.cancel()
        pollTask = Task {
            while !Task.isCancelled {
                await refreshStatus()
                try? await Task.sleep(nanoseconds: phase == "recording" ? 1_000_000_000 : 3_000_000_000)
            }
        }
    }

    func stopPolling() {
        pollTask?.cancel()
        pollTask = nil
    }

    func saveSettings(url: String, tok: String) {
        serverUrl = url.trimmingCharacters(in: .whitespacesAndNewlines)
        token = tok.trimmingCharacters(in: .whitespacesAndNewlines)
        UserDefaults.standard.set(serverUrl, forKey: "jarvis_url")
        UserDefaults.standard.set(token, forKey: "jarvis_token")
        Task { await refreshStatus() }
    }

    func toggleTalk() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            let data = try await request(path: "/api/v1/talk/toggle", method: "POST")
            applySnapshot(data, hapticOnTransition: true)
        } catch {
            notice = .failed
            WKInterfaceDevice.current().play(.failure)
        }
    }

    func cancelTalk() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        if let data = try? await request(path: "/api/v1/talk/cancel", method: "POST") {
            applySnapshot(data, hapticOnTransition: false)
            WKInterfaceDevice.current().play(.stop)
        }
    }

    func refreshStatus() async {
        guard !token.isEmpty else {
            notice = .needsToken
            return
        }
        if let data = try? await request(path: "/api/v1/status", method: "GET") {
            applySnapshot(data, hapticOnTransition: false)
        }
    }

    private func request(path: String, method: String) async throws -> [String: Any] {
        let base = serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard let url = URL(string: base + path) else { throw URLError(.badURL) }
        var req = URLRequest(url: url, timeoutInterval: 8)
        req.httpMethod = method
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if method == "POST" { req.httpBody = Data("{}".utf8) }
        let (bytes, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw URLError(.badServerResponse)
        }
        return (try JSONSerialization.jsonObject(with: bytes) as? [String: Any]) ?? [:]
    }

    private func applySnapshot(_ json: [String: Any], hapticOnTransition: Bool) {
        let prev = phase
        let next = (json["phase"] as? String) ?? "idle"
        phase = next
        recordingSec = (json["recordingSec"] as? Double) ?? 0
        if let dev = json["device"] as? [String: Any] {
            glassesConnected = (dev["glassesConnected"] as? Bool) ?? false
            battery = dev["battery"] as? Int
        }
        if hapticOnTransition {
            if next == "recording" && prev != "recording" {
                // Vibrate ONLY when glasses confirmed live audio stream
                WKInterfaceDevice.current().play(.start)
            } else if next == "thinking" {
                WKInterfaceDevice.current().play(.success)
            } else if (json["ok"] as? Bool) == false {
                WKInterfaceDevice.current().play(.failure)
            }
        }
        if let err = json["error"] as? String, !err.isEmpty {
            notice = .error(err)
        } else {
            notice = .active
        }
    }
}

@available(watchOS 11.0, *)
struct JarvisWatchView: View {
    @StateObject private var vm = JarvisWatchController()
    @State private var showingSettings = false
    @AppStorage("displayLanguage") private var language = DisplayLanguage.system
    @Environment(\.locale) private var locale

    private func text(_ zh: String, _ en: String) -> String {
        language.text(zh,en,locale: locale)
    }

    private var statusNote: String {
        switch vm.notice {
        case .ready: return text("准备就绪", "Ready")
        case .failed: return text("连接失败", "Connection failed")
        case .needsToken: return text("请先填入令牌", "Enter your token")
        case .error(let detail): return detail
        case .active:
            switch vm.phase {
            case "recording": return String(format: text("正在听 %.0f 秒","Listening %.0fs"), vm.recordingSec)
            case "thinking": return text("Jarvis 处理中…", "Thinking…")
            case "speaking": return text("眼镜正在播报", "Speaking")
            default:
                guard vm.glassesConnected else { return text("等待眼镜连接", "Waiting for glasses") }
                return text("眼镜在线","Connected") + (vm.battery.map { " · \($0)%" } ?? "")
            }
        }
    }

    var body: some View {
        VStack(spacing: 8) {
            Text(statusNote)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .lineLimit(2)
                .minimumScaleFactor(0.8)

            Button {
                Task { await vm.toggleTalk() }
            } label: {
                Label(
                    primaryLabel,
                    systemImage: vm.phase == "recording" ? "stop.circle.fill" : "mic.fill"
                )
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(vm.phase == "recording" ? .red : .blue)
            .handGestureShortcut(.primaryAction)
            .disabled(vm.busy || vm.token.isEmpty)

            HStack {
                if vm.phase != "idle" {
                    Button(text("取消", "Cancel")) {
                        Task { await vm.cancelTalk() }
                    }
                    .font(.footnote)
                }
                Button {
                    showingSettings = true
                } label: {
                    Image(systemName: "gearshape")
                        .accessibilityLabel(text("设置","Settings"))
                }
                .font(.footnote)
            }
        }
        .padding(.horizontal, 6)
        .onAppear { vm.startPolling() }
        .onDisappear { vm.stopPolling() }
        .sheet(isPresented: $showingSettings) {
            SettingsSheet(vm: vm)
        }
    }

    private var primaryLabel: String {
        switch vm.phase {
        case "recording": return text("停止并发送", "Stop and send")
        case "thinking", "speaking": return text("打断并重说", "Interrupt")
        default: return text("开始对 Jarvis 说", "Talk to Jarvis")
        }
    }
}

private struct SettingsSheet: View {
    @ObservedObject var vm: JarvisWatchController
    @Environment(\.dismiss) private var dismiss
    @State private var urlDraft: String = ""
    @State private var tokenDraft: String = ""
    @AppStorage("displayLanguage") private var language = DisplayLanguage.system
    @Environment(\.locale) private var locale

    var body: some View {
        Form {
            Picker(language.text("语言", "Language", locale: locale), selection: $language) {
                Text(language.text("跟随系统", "Follow system", locale: locale)).tag(DisplayLanguage.system)
                Text(verbatim: "简体中文").tag(DisplayLanguage.zh)
                Text(verbatim: "English").tag(DisplayLanguage.en)
            }
            TextField(language.text("主机地址", "Host URL", locale: locale), text: $urlDraft)
            SecureField(language.text("令牌", "Token", locale: locale), text: $tokenDraft)
            Button(language.text("保存", "Save", locale: locale)) {
                vm.saveSettings(url: urlDraft, tok: tokenDraft)
                dismiss()
            }
        }
        .onAppear {
            urlDraft = vm.serverUrl
            tokenDraft = vm.token
        }
    }
}
#endif
