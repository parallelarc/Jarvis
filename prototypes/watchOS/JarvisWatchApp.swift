#if os(watchOS)
import Foundation
import SwiftUI
import WatchKit

/// Complete standalone watchOS SwiftUI client for Jarvis (`jarvisd`, vX.X.X).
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
    @Published var statusNote: String = "准备就绪"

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
            statusNote = "连接失败"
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
            statusNote = "请先填入 Token"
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
            statusNote = err
        } else {
            switch next {
            case "recording": statusNote = String(format: "正在听 %.0fs", recordingSec)
            case "thinking": statusNote = "Jarvis 处理中…"
            case "speaking": statusNote = "眼镜正在播报"
            default: statusNote = glassesConnected ? "眼镜在线\(battery.map { " · \($0)%" } ?? "")" : "等待眼镜连接"
            }
        }
    }
}

@available(watchOS 11.0, *)
struct JarvisWatchView: View {
    @StateObject private var vm = JarvisWatchController()
    @State private var showingSettings = false

    var body: some View {
        VStack(spacing: 8) {
            Text(vm.statusNote)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .lineLimit(1)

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
                    Button("取消") {
                        Task { await vm.cancelTalk() }
                    }
                    .font(.footnote)
                }
                Button {
                    showingSettings = true
                } label: {
                    Image(systemName: "gearshape")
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
        case "recording": return "停止并发送"
        case "thinking", "speaking": return "打断并重说"
        default: return "开始对 Jarvis 说"
        }
    }
}

private struct SettingsSheet: View {
    @ObservedObject var vm: JarvisWatchController
    @Environment(\.dismiss) private var dismiss
    @State private var urlDraft: String = ""
    @State private var tokenDraft: String = ""

    var body: some View {
        Form {
            TextField("Mac URL", text: $urlDraft)
            TextField("Token", text: $tokenDraft)
            Button("保存") {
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
