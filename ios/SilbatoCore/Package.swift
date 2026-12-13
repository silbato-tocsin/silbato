// swift-tools-version:5.9
import PackageDescription

// The platform-independent heart of Silbato: reading spreadsheets, spotting the plate column,
// matching plates against lists, deciding when to alert. No camera, no UI, no network.
// A Swift port of the Java core in ../../core, kept behaviorally identical.
let package = Package(
    name: "SilbatoCore",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "SilbatoCore", targets: ["SilbatoCore"])],
    targets: [
        .target(name: "SilbatoCore"),
        .testTarget(name: "SilbatoCoreTests", dependencies: ["SilbatoCore"]),
    ]
)
