// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "Jarvis",
    defaultLocalization: "en",
    platforms: [.iOS(.v17), .macOS(.v14)],
    targets: [
        .executableTarget(name: "Jarvis", resources: [.process("Resources")]),
        .testTarget(name: "JarvisTests", dependencies: ["Jarvis"])
    ]
)
