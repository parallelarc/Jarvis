#if os(macOS)
import AppKit
import SwiftUI
import Testing
@testable import Jarvis

/// Optional offline snapshots of the very same views used by the iPhone target.
/// They exercise layout and localization, not UIKit or simulator behavior.
@Test @MainActor
func renderExamples() throws {
    guard let folder = ProcessInfo.processInfo.environment["JARVIS_PREVIEW_DIR"] else { return }
    let output = URL(fileURLWithPath: folder, isDirectory: true)
    try FileManager.default.createDirectory(at: output, withIntermediateDirectories: true)
    NSApplication.shared.setActivationPolicy(.prohibited)
    let model = Companion()
    model.showSample()
    for language in [Language.chinese, .english] {
        let words = Words(language)
        let sample = Sample.entries(words)[2]
        func write(_ name: String, _ view: some View, width: CGFloat = 390) throws {
            let content = view.environment(model)
                .environment(\.locale, words.locale)
                .environment(\.words, words)
                .environment(\.colorScheme, .dark)
                .jarvisStyle()
                .frame(width: width, height: 780, alignment: .top)
                .background(Palette.canvas)
            // ImageRenderer omits AppKit-backed scroll views. Host the actual hierarchy offscreen.
            let bounds = CGRect(x: 0, y: 0, width: width, height: 780)
            let host = NSHostingView(rootView: content)
            let window = NSWindow(contentRect: bounds, styleMask: .borderless, backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false
            defer { window.close() }
            window.contentView = host
            host.layoutSubtreeIfNeeded()
            let bitmap = try #require(host.bitmapImageRepForCachingDisplay(in: bounds))
            host.cacheDisplay(in: bounds, to: bitmap)
            let png = try #require(bitmap.representation(using: .png, properties: [:]))
            // A blank container can also yield a valid PNG. Verify actual foreground pixels.
            let hasContent = stride(from: 8, to: bitmap.pixelsHigh, by: 8).contains { y in
                stride(from: 8, to: bitmap.pixelsWide, by: 8).contains { x in
                    (bitmap.colorAt(x: x, y: y)?.usingColorSpace(.sRGB)?.blueComponent ?? 0) > 0.6
                }
            }
            #expect(hasContent)
            try png.write(to: output.appendingPathComponent("\(name)-\(language.rawValue).png"))
        }
        try write("home", Home(configure: {}, openHistory: {}))
        try write("chats", Conversations(configure: {}))
        try write("detail", TurnDetail(id: sample.id), width: 320)
        try write("profile", Profile(language: .constant(language), configure: {}))
        try write("setup", ConnectionSheet(address: ""))
    }
}
#endif
