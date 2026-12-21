#if os(watchOS)
import SwiftUI

/// The paired controller supplies its acknowledged state and sends the requested edge.
/// The same event identifier must be reused when retrying delivery.
@available(watchOS 11.0, *)
struct VoiceButton: View {
    enum Edge: String, Codable { case start, submit }
    struct Request: Codable {
        let id: UUID
        let edge: Edge
    }
    let recording: Bool
    let connected: Bool
    let pending: Bool
    let send: (Request) -> Void

    var body: some View {
        Button {
            send(Request(id: UUID(), edge: recording ? .submit : .start))
        } label: {
            Label(recording ? "停止并发送" : "开始收音",
                  systemImage: recording ? "stop.fill" : "mic.fill")
        }
        .handGestureShortcut(.primaryAction)
        .disabled(!connected || pending)
    }
}
#endif
