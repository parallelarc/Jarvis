import Foundation
import Observation

/// Owning the connection here keeps tab changes and language switches out of the network lifecycle.
@MainActor @Observable
final class Companion {
    enum Mode: Equatable { case setup, sample, connected(URL) }

    private(set) var mode: Mode = .setup
    private(set) var generation = UUID()
    private(set) var snapshot: Snapshot?
    private(set) var checkedAt: Date?
    private(set) var lastCheck: ConnectorError?
    private(set) var checking = false
    private(set) var loadingHistory = false
    private(set) var historyError: ConnectorError?
    private(set) var didLoadHistory = false
    private(set) var connecting = false
    private(set) var records: [Entry] = []
    private var reader: (any Reader)?
    private let store: any CredentialStore
    private let makeReader: (Credential) -> any Reader
    private var installed = false

    init(store: any CredentialStore = DeviceKeychain(),
         makeReader: @escaping (Credential) -> any Reader = { Connector($0) }) {
        self.store = store
        self.makeReader = makeReader
    }

    var host: String {
        if case .connected(let origin) = mode { return origin.absoluteString }
        return ""
    }

    func restore() {
        guard !installed else { return }
        installed = true
        do {
            if let credential = try store.read() {
                replace(.connected(credential.origin), reader: makeReader(credential))
            }
        } catch { lastCheck = .keychain }
    }

    func showSample() {
        guard mode == .setup else { return }
        installed = true
        replace(.sample, snapshot: Sample.snapshot)
    }

    /// Verify before replacing the saved origin. A failed edit leaves the previous reader usable.
    func connect(address: String, token: String) async throws {
        guard !connecting else { throw ConnectorError.unavailable }
        connecting = true
        defer { connecting = false }
        let generation = self.generation
        let credential = try Credential(address: address, token: token)
        let candidate = makeReader(credential)
        let result = try await candidate.status()
        try Task.checkCancellation()
        guard generation == self.generation else { throw CancellationError() }
        try store.save(credential)
        installed = true
        replace(.connected(credential.origin), reader: candidate, snapshot: result)
    }

    func disconnect() throws {
        if case .connected = mode { try store.delete() }
        replace(.setup)
    }

    private func replace(_ mode: Mode, reader: (any Reader)? = nil, snapshot: Snapshot? = nil) {
        generation = UUID()
        self.mode = mode
        self.reader = reader
        self.snapshot = snapshot
        lastCheck = nil
        checkedAt = snapshot == nil ? nil : Date()
        checking = false
        records.removeAll()
        didLoadHistory = false
        historyError = nil
        loadingHistory = false
    }

    func refresh() async {
        guard let reader, !checking else { return }
        let generation = self.generation
        checking = true
        defer { if generation == self.generation { checking = false } }
        do {
            let result = try await reader.status()
            guard generation == self.generation, !Task.isCancelled else { return }
            snapshot = result
            checkedAt = Date()
            lastCheck = nil
        } catch {
            guard generation == self.generation, !Task.isCancelled else { return }
            lastCheck = .describe(error)
            snapshot = nil
        }
    }

    func history() async {
        guard let reader, !loadingHistory else { return }
        let generation = self.generation
        loadingHistory = true
        defer { if generation == self.generation { loadingHistory = false } }
        do {
            let result = try await reader.history(limit: 80)
            guard generation == self.generation, !Task.isCancelled else { return }
            records = result
            didLoadHistory = true
            historyError = nil
        } catch {
            guard generation == self.generation, !Task.isCancelled else { return }
            // Retain the last successful page while this host is selected.
            historyError = .describe(error)
        }
    }

    func media(_ source: Resource) async throws -> Data {
        guard let reader else { throw ConnectorError.offline }
        let generation = self.generation
        let result = try await reader.data(source)
        try Task.checkCancellation()
        guard generation == self.generation else { throw CancellationError() }
        return result
    }
}

enum Sample {
    static let snapshot = Snapshot(
        ok: true, phase: "idle", pendingWork: false, awaitingVoiceAnswer: false,
        device: Device(phoneConnected: true, glassesConnected: true, battery: 82, caseBattery: 67,
                       mount: "DON", hinge: "OPEN", updatedAt: nil)
    )

    static func entries(_ words: Words) -> [Entry] {
        (1...3).map { index in
            let id = "sample-\(index)"
            let turn = Turn(turnId: id, status: "completed",
                            question: words["sample.q\(index)"], answer: words["sample.a\(index)"],
                            startedAtMs: nil, audioName: nil, images: nil, tools: nil)
            return Entry(id: .init(turnID: id, segment: 0), turn: turn)
        }
    }
}
