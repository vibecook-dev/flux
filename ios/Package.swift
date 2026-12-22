// swift-tools-version: 5.9
import PackageDescription

// The application compiles the same files. Test the API and playback
// policy independently from SwiftUI and AVKit.
let package = Package(
    name: "FluxCore",
    platforms: [.iOS(.v17), .macOS(.v13)],
    targets: [
        .target(name: "FluxCore", path: "FluxCore"),
        .testTarget(name: "FluxCoreTests", dependencies: ["FluxCore"], path: "Tests")
    ]
)
