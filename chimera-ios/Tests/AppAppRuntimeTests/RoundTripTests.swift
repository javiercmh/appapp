import AppAppCore
import Foundation
import Testing
@testable import AppAppRuntime

/// Cross-platform round trip, run on demand with a ZIP exported by Android:
///   APP2_ROUNDTRIP_IN=<android.zip> APP2_ROUNDTRIP_OUT=<iphone.zip> swift test --filter RoundTripTests
/// It imports the Android package as a new app, runs it unchanged in WebKit, adds a note through
/// the Starter Demo UI and a binary photo through the bridge, and exports the result for Android.
@MainActor
@Suite struct RoundTripTests {
    static let input = ProcessInfo.processInfo.environment["APP2_ROUNDTRIP_IN"]
    static let output = ProcessInfo.processInfo.environment["APP2_ROUNDTRIP_OUT"]

    @Test(.enabled(if: input != nil && output != nil))
    func androidPackageRunsAndExportsBack() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: nil)
        _ = try repository.ensureInitialized(seedStarter: false)
        let app = try repository.importZip(URL(fileURLWithPath: Self.input!))
        let grants = SubappGrants(file: root.appendingPathComponent("grants.json"))
        let session = try await launch(app, grants: grants, root: root)

        #expect(try await waitFor(session, "document.getElementById('feed').textContent.includes('Written on Android')") != nil)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.isNative)") as? Bool == true)
        _ = try await session.evaluate("document.getElementById('note-input').value='Written on iPhone';document.getElementById('btn-save').click();true")
        #expect(try await waitFor(session, "document.getElementById('feed').textContent.includes('Written on iPhone')") != nil)
        let wrote = try await session.evaluate("""
            (() => { const c = document.createElement('canvas'); c.width = 64; c.height = 48;
              const g = c.getContext('2d'); g.fillStyle = '#e11d48'; g.fillRect(0, 0, 64, 48);
              return window.AndroidStorage.writeFileBase64('photo_iphone.jpg', c.toDataURL('image/jpeg', 0.9)); })()
            """)
        #expect(wrote as? Bool == true)

        let files = WorkspaceFiles.regularFiles(app.workspace).map(\.relativePath).filter { $0 != "app.log" }
        let out = URL(fileURLWithPath: Self.output!)
        try? FileManager.default.removeItem(at: out)
        try WorkspacePackage.export(workspace: app.workspace, selected: files, to: out)
        let photo = try Data(contentsOf: app.workspace.appendingPathComponent("photo_iphone.jpg"))
        print("ROUNDTRIP photo_iphone.jpg sha256=\(SubappBackupArchive.sha256(photo)) bytes=\(photo.count)")
        #expect(photo.starts(with: [0xFF, 0xD8]))
    }
}
