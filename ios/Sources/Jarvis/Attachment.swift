import AVFoundation
import ImageIO
import SwiftUI

/// Fetch only after an explicit tap. No thumbnail, recording or decoded pixels go into a disk cache.
struct Attachment: View {
    @Environment(Companion.self) private var model
    @Environment(\.words) private var words
    @Environment(\.scenePhase) private var phase
    let source: Resource
    var index = 1
    @State private var player: AVAudioPlayer?
    @State private var playing = false
    @State private var image: CGImage?
    @State private var fetching = false
    @State private var issue: ConnectorError?

    private var label: String {
        if issue != nil { return words["retry"] }
        if case .photo = source { return words.formatted("image.open", index) }
        return words[playing ? "recording.pause" : "recording.play"]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let issue { Problem(issue: issue) }
            if let image {
                Image(decorative: image, scale: 1)
                    .resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius: 14))
                    .accessibilityElement().accessibilityLabel(words.formatted("image.number", index))
            } else if fetching {
                ProgressView(words["loading"])
            } else {
                Button {
                    if playing { pause() }
                    else if let player { play(player) }
                    else { fetching = true }
                } label: {
                    Label(label, systemImage: icon).frame(minHeight: 44)
                }
            }
        }
        .task(id: fetching) {
            guard fetching else { return }
            issue = nil
            defer { fetching = false }
            do {
                let body = try await model.media(source)
                try Task.checkCancellation()
                switch source {
                case .recording:
                    guard phase == .active else { return }
                    guard let audio = try? AVAudioPlayer(data: body) else { throw ConnectorError.unreadable }
                    player = audio
                    play(audio)
                case .photo:
                    let frame = try await Self.thumbnail(body)
                    try Task.checkCancellation()
                    image = frame
                default: throw ConnectorError.missingAsset
                }
            } catch {
                if !Task.isCancelled { issue = .describe(error) }
            }
        }
        .task(id: playing) {
            while playing && !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                if !Task.isCancelled && player?.isPlaying != true { playing = false }
            }
        }
        .onDisappear { pause() }
        .onChange(of: phase) { _, next in
            if next != .active { fetching = false; pause() }
        }
    }

    private var icon: String {
        if case .photo = source { return "photo" }
        return playing ? "pause.circle" : "play.circle"
    }

    private func pause() {
        player?.pause()
        playing = false
    }

    private func play(_ audio: AVAudioPlayer) {
        issue = nil
        guard phase == .active, audio.play() else {
            issue = .unreadable
            player = nil
            return
        }
        playing = true
    }

    nonisolated static func thumbnail(_ data: Data) async throws -> CGImage {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            throw ConnectorError.unreadable
        }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                         kCGImageSourceCreateThumbnailWithTransform: true,
                                         kCGImageSourceThumbnailMaxPixelSize: 2400]
        guard let frame = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw ConnectorError.unreadable
        }
        return frame
    }
}
