// swift-tools-version:6.0
import PackageDescription

// Shared code for the iPhone host. AppAppCore is Foundation-only; AppAppRuntime adds WebKit and
// builds for iOS and macOS, so the runtime is exercised headlessly on a Mac by the tests and the
// harness while the iOS app target (see project.yml) supplies the UIKit/SwiftUI shell.
let package = Package(
    name: "AppAppKit",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [
        .library(name: "AppAppCore", targets: ["AppAppCore"]),
        .library(name: "AppAppRuntime", targets: ["AppAppRuntime"]),
        .executable(name: "appapp-harness", targets: ["AppAppHarness"]),
    ],
    targets: [
        .target(name: "AppAppCore"),
        .target(name: "AppAppRuntime", dependencies: ["AppAppCore"]),
        .executableTarget(
            name: "AppAppHarness", dependencies: ["AppAppCore", "AppAppRuntime"], exclude: ["Info.plist"],
            // WebKit's per-identifier website data stores need a bundle identifier.
            linkerSettings: [.unsafeFlags(["-Xlinker", "-sectcreate", "-Xlinker", "__TEXT", "-Xlinker", "__info_plist",
                                           "-Xlinker", "Sources/AppAppHarness/Info.plist"])]
        ),
        .testTarget(name: "AppAppCoreTests", dependencies: ["AppAppCore"]),
        .testTarget(name: "AppAppRuntimeTests", dependencies: ["AppAppCore", "AppAppRuntime"]),
    ],
    swiftLanguageModes: [.v5]
)
