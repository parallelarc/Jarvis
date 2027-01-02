#if os(macOS)
import Foundation
import ImageIO
import Testing

private let root = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()

@Test func sameApplicationSourcesAndResources() throws {
    let path = root.appending(path: "Jarvis.xcodeproj/project.pbxproj")
    let plist = try PropertyListSerialization.propertyList(from: Data(contentsOf: path), format: nil)
    let project = try #require(plist as? [String: Any])
    let objects = try #require(project["objects"] as? [String: [String: Any]])
    let rootID = try #require(project["rootObject"] as? String)
    let targetIDs = try #require(objects[rootID]?["targets"] as? [String])
    #expect(targetIDs.count == 1)
    let target = try #require(targetIDs.first)
    #expect(objects[target]?["productType"] as? String == "com.apple.product-type.application")
    let scheme = root.appending(path: "Jarvis.xcodeproj/xcshareddata/xcschemes/Jarvis.xcscheme")
    #expect(try String(contentsOf: scheme, encoding: .utf8).contains("BlueprintIdentifier=\"\(target)\""))

    var paths: [String: String] = [:]
    func walk(_ id: String, directory: String) throws {
        let item = try #require(objects[id])
        let path = directory + ((item["path"] as? String).map { $0 + "/" } ?? "")
        if let children = item["children"] as? [String] {
            for child in children { try walk(child, directory: path) }
        } else if let name = item["path"] as? String {
            paths[id] = directory + name
        }
    }
    try walk(#require(objects[rootID]?["mainGroup"] as? String), directory: "")
    let phases = try #require(objects[target]?["buildPhases"] as? [String])
    var included = Set<String>()
    for phase in phases {
        let files = try #require(objects[phase]?["files"] as? [String])
        for file in files {
            let ref = try #require(objects[file]?["fileRef"] as? String)
            for item in objects[ref]?["children"] as? [String] ?? [ref] {
                let relative = try #require(paths[item])
                #expect(FileManager.default.fileExists(atPath: root.appending(path: relative).path))
                included.insert(relative)
            }
        }
    }
    let src = "Sources/Jarvis/"
    let sources = try FileManager.default.contentsOfDirectory(atPath: root.appending(path: src).path)
        .filter { $0.hasSuffix(".swift") }.map { src + $0 }
    #expect(Set(included.filter { $0.hasSuffix(".swift") }) == Set(sources))
    for locale in ["zh-Hans", "en"] {
        #expect(included.contains("\(src)Resources/\(locale).lproj/Localizable.strings"))
        #expect(included.contains("App/\(locale).lproj/InfoPlist.strings"))
    }
    #expect(included.contains("App/Assets.xcassets"))
}

@Test func applicationIcon() throws {
    let url = root.appending(path: "App/Assets.xcassets/AppIcon.appiconset/Jarvis.png")
    let source = try #require(CGImageSourceCreateWithURL(url as CFURL, nil))
    let icon = try #require(CGImageSourceCreateImageAtIndex(source, 0, nil))
    #expect(icon.width == 1024 && icon.height == 1024)
    #expect([CGImageAlphaInfo.none, .noneSkipFirst, .noneSkipLast].contains(icon.alphaInfo))
}
#endif
