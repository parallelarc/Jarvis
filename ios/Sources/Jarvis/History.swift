import Foundation

struct Snapshot: Decodable, Sendable, Equatable {
    let ok: Bool
    let phase: String
    let pendingWork: Bool?
    let awaitingVoiceAnswer: Bool?
    let device: Device

    var activity: String {
        if awaitingVoiceAnswer == true { return "waiting" }
        switch phase {
        case "idle": return pendingWork == true ? "working" : "idle"
        case "starting", "recording", "thinking", "speaking": return phase
        default: return "unknown"
        }
    }
}

struct Device: Decodable, Sendable, Equatable {
    let phoneConnected: Bool
    let glassesConnected: Bool
    let battery: Int?
    let caseBattery: Int?
    let mount: String?
    let hinge: String?
    let updatedAt: Double?

    var connected: Bool { phoneConnected && glassesConnected }
    var wearing: String {
        if !connected { return "disconnected" }
        if hinge == "CLOSED" { return "folded" }
        switch mount {
        case "DOFF": return "offHead"
        case "DON": return "worn"
        default: return "connected"
        }
    }

    /// Connector retains its last telemetry after the Android relay disconnects.
    func percent(_ value: Int?) -> Int? {
        guard connected, let value, (0...100).contains(value) else { return nil }
        return value
    }
}

struct History: Decodable, Sendable {
    let ok: Bool
    let turns: [Turn]

    // One Codex turn can contain several voice recordings with the same turnId.
    // Use a stable segment ordinal within a turn, including when earlier turns are added.
    var entries: [Entry] {
        var occurrences: [String: Int] = [:]
        return turns.map { turn in
            let segment = occurrences[turn.turnId, default: 0]
            occurrences[turn.turnId] = segment + 1
            return Entry(id: .init(turnID: turn.turnId, segment: segment), turn: turn)
        }.reversed()
    }
}

struct Entry: Identifiable, Sendable, Equatable {
    struct ID: Hashable, Sendable {
        let turnID: String
        let segment: Int
    }
    let id: ID
    let turn: Turn

    func matches(_ search: String, words: Words) -> Bool {
        let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let tools = turn.tools ?? []
        return query.isEmpty || ([turn.question, turn.answer] + tools + tools.map(words.tool)).contains {
            $0.localizedStandardContains(query)
        }
    }
}

struct Turn: Decodable, Equatable, Sendable {
    let turnId: String
    let status: String
    let question: String
    let answer: String
    let startedAtMs: Int64?
    let audioName: String?
    let images: [Picture]?
    let tools: [String]?

    var date: Date? {
        startedAtMs.map { Date(timeIntervalSince1970: Double($0) / 1000) }
    }

    var recording: Resource? {
        guard let audioName, !audioName.isEmpty else { return nil }
        let source = Resource.recording(audioName)
        return (try? source.path()) != nil ? source : nil
    }
}

struct Picture: Decodable, Sendable, Equatable {
    let filename: String
    let exists: Bool
    var resource: Resource? {
        let source = Resource.photo(filename)
        return exists && (try? source.path()) != nil ? source : nil
    }
}
