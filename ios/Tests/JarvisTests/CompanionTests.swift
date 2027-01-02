import Foundation
import Testing
@testable import Jarvis

private final class MemoryStore: CredentialStore, @unchecked Sendable {
    private let lock = NSLock()
    private var saved: Credential?
    private var calls = 0
    private let rejectWrites: Bool

    init(_ saved: Credential? = nil, rejectWrites: Bool = false) {
        self.saved = saved
        self.rejectWrites = rejectWrites
    }
    var touched: Bool { lock.withLock { calls > 0 } }
    func read() throws -> Credential? { lock.withLock { calls += 1; return saved } }
    func save(_ credential: Credential) throws {
        guard !rejectWrites else { throw ConnectorError.keychain }
        lock.withLock { calls += 1; saved = credential }
    }
    func delete() throws { lock.withLock { calls += 1; saved = nil } }
}

private actor TestHost: Reader {
    var failure: ConnectorError?
    var parked: CheckedContinuation<Void, Never>?
    var delayHistory = false
    private(set) var statusRequests = 0
    private(set) var historyRequests = 0

    func status() async throws -> Snapshot {
        statusRequests += 1
        if let failure { throw failure }
        return Sample.snapshot
    }
    func history(limit: Int) async throws -> [Entry] {
        historyRequests += 1
        if let failure { throw failure }
        if delayHistory { await withCheckedContinuation { parked = $0 } }
        return Sample.entries(Words(.english))
    }
    func data(_ resource: Resource) async throws -> Data { Data() }
    func fail(_ issue: ConnectorError?) { failure = issue }
    func delay() { delayHistory = true }
    func release() {
        delayHistory = false
        parked?.resume()
        parked = nil
    }
}

private let originA = "https://primary.example.org"
private let originB = "https://alternate.example.org"
private let key = "sample-value"

@Test @MainActor func samplesNeverTouchCredentialsOrHost() async throws {
    let store = MemoryStore()
    let model = Companion(store: store, makeReader: { _ in
        Issue.record("Demo must not start a connector")
        return TestHost()
    })
    model.showSample()
    model.restore()
    await model.refresh()
    await model.history()
    #expect(model.mode == .sample)
    #expect(model.snapshot == Sample.snapshot)
    #expect(model.host.isEmpty)
    try model.disconnect()
    #expect(model.mode == .setup)
    #expect(!store.touched)
}

@Test @MainActor func saveRestoreAndForget() async throws {
    let host = TestHost()
    let store = MemoryStore()
    let model = Companion(store: store, makeReader: { _ in host })
    model.restore()
    #expect(model.mode == .setup)
    try await model.connect(address: originA, token: key)
    #expect(model.host == originA)
    #expect(model.snapshot?.device.connected == true)
    #expect(await host.statusRequests == 1)
    #expect(await host.historyRequests == 0)
    let restored = Companion(store: store, makeReader: { _ in host })
    restored.restore()
    #expect(restored.host == originA)
    #expect(restored.snapshot == nil)
    await restored.refresh()
    await restored.history()
    #expect(restored.didLoadHistory && restored.records.count == 3)
    try restored.disconnect()
    #expect(try store.read() == nil)
    #expect(restored.snapshot == nil && restored.records.isEmpty)
}

@Test @MainActor func failedEditsPreserveExistingConnection() async throws {
    let previous = try Credential(address: originA, token: key)
    let store = MemoryStore(previous)
    let ready = TestHost()
    let rejected = TestHost()
    await rejected.fail(.unauthorized)
    let model = Companion(store: store, makeReader: { $0 == previous ? ready : rejected })
    model.restore()
    await model.refresh()
    await model.history()
    let before = model.generation
    do {
        try await model.connect(address: originB, token: "test")
        Issue.record("Rejected credential was accepted")
    } catch { #expect(error as? ConnectorError == .unauthorized) }
    #expect(model.generation == before)
    #expect(model.host == originA)
    #expect(try store.read() == previous)
    #expect(!model.records.isEmpty)
    #expect(model.snapshot != nil)
}

@Test @MainActor func saveFailureDoesNotPublishUnsealedCredential() async throws {
    let model = Companion(store: MemoryStore(rejectWrites: true), makeReader: { _ in TestHost() })
    do {
        try await model.connect(address: originB, token: key)
        Issue.record("Failed credential storage must abort setup")
    } catch { #expect(error as? ConnectorError == .keychain) }
    #expect(model.mode == .setup)
    #expect(!model.connecting)
}

@Test @MainActor func transientLossKeepsHistoryOnly() async throws {
    let host = TestHost()
    let model = Companion(store: MemoryStore(), makeReader: { _ in host })
    try await model.connect(address: originA, token: key)
    await model.history()
    let previous = model.records
    await host.fail(.timeout)
    await model.refresh()
    await model.history()
    #expect(model.snapshot == nil)
    #expect(model.lastCheck == .timeout)
    #expect(model.historyError == .timeout)
    #expect(!model.records.isEmpty && previous == model.records)
    await host.fail(nil)
    await model.refresh()
    await model.history()
    #expect(model.snapshot != nil)
    #expect(model.lastCheck == nil && model.historyError == nil)
    try await model.connect(address: originB, token: "test")
    #expect(model.records.isEmpty && !model.didLoadHistory)
}

@Test @MainActor func lateHistoryCannotRepopulateForgottenConnection() async throws {
    let host = TestHost()
    await host.delay()
    let model = Companion(store: MemoryStore(), makeReader: { _ in host })
    try await model.connect(address: originA, token: key)
    let pending = Task { await model.history() }
    while await host.historyRequests == 0 { await Task.yield() }
    try model.disconnect()
    await host.release()
    await pending.value
    #expect(model.mode == .setup)
    #expect(model.records.isEmpty && !model.loadingHistory)
}

@Test func disconnectedTelemetryIsNotReportedAsLive() {
    let retained = Device(phoneConnected: false, glassesConnected: true, battery: 65, caseBattery: 99,
                          mount: "DON", hinge: "OPEN", updatedAt: nil)
    #expect(!retained.connected)
    #expect(retained.percent(retained.battery) == nil)
    #expect(retained.wearing == "disconnected")
    #expect(Sample.snapshot.device.percent(-1) == nil)
    #expect(Sample.snapshot.device.percent(101) == nil)
    #expect(Sample.snapshot.device.percent(0) == 0)
    #expect(Sample.snapshot.device.percent(100) == 100)
    let folded = Device(phoneConnected: true, glassesConnected: true, battery: nil, caseBattery: nil,
                        mount: "DON", hinge: "CLOSED", updatedAt: 123)
    #expect(folded.wearing == "folded")
    let waiting = Snapshot(ok: true, phase: "idle", pendingWork: true, awaitingVoiceAnswer: true, device: folded)
    #expect(waiting.activity == "waiting")
}
