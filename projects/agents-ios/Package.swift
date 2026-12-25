// swift-tools-version: 6.0
import Foundation
import PackageDescription

// The iOS image can only link the vendored amalgamation (tools/fetch-sqlite.py puts it there);
// a host test run without it uses the system library instead.
let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().path
let vendored = FileManager.default.fileExists(atPath: root + "/Sources/CSQLite/vendor/sqlite3.c")

// UIKit and Metal callbacks predate Sendable annotations, so those layers stay in Swift 5 mode.
let appleMode: [SwiftSetting] = [.swiftLanguageMode(.v5)]

let package = Package(
    name: "AgentsApp",
    platforms: [.iOS(.v18), .macOS(.v15)],
    products: [
        .library(name: "AgentsApp", targets: ["AgentsApp"]),
        .library(name: "AgentsCore", targets: ["AgentsCore"]),
    ],
    targets: [
        .target(
            name: "CSQLite",
            exclude: vendored ? ["vendor"] : [],
            cSettings: [
                .define("SQLITE_THREADSAFE", to: "2"),
                .define("SQLITE_OMIT_LOAD_EXTENSION"),
                .define("SQLITE_DQS", to: "0"),
            ],
            linkerSettings: vendored ? [] : [.linkedLibrary("sqlite3")]),
        .target(name: "AgentsCore", dependencies: ["CSQLite"]),
        .target(name: "AgentsNet", dependencies: ["AgentsCore"], swiftSettings: appleMode),
        .target(
            name: "AgentsMetal", dependencies: ["AgentsCore"],
            // Copied, not compiled: Linux has no metal compiler, so the app builds the library at launch.
            resources: [.copy("TermShaders.metal")],
            swiftSettings: appleMode),
        .target(
            name: "AgentsUI", dependencies: ["AgentsCore", "AgentsNet", "AgentsMetal"],
            swiftSettings: appleMode),
        .target(
            name: "AgentsApp", dependencies: ["AgentsCore", "AgentsNet", "AgentsMetal", "AgentsUI"],
            // SwiftPM rejects a top-level Info.plist resource; xtool.yml packs these files instead.
            exclude: ["Resources"],
            swiftSettings: appleMode),
        .testTarget(
            name: "AgentsCoreTests", dependencies: ["AgentsCore"],
            resources: [.copy("Fixtures")]),
    ]
)
