import Foundation
import Testing
@testable import AppAppCore

/// The bundled Starter Demo in the Android assets: the single source of the starter template.
let starterTemplate = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    .appendingPathComponent("app/src/main/assets/starter_template")

func temporaryDirectory() throws -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent("app2-tests-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

@Suite struct PathTests {
    @Test func acceptedFormsNormalize() {
        #expect(WorkspaceFiles.normalize("data/entries.json") == "data/entries.json")
        #expect(WorkspaceFiles.normalize("/data/entries.json") == "data/entries.json")
        #expect(WorkspaceFiles.normalize("./data//entries.json") == "data/entries.json")
        #expect(WorkspaceFiles.normalize(" my file%.txt ") == "my_file_.txt")
        #expect(WorkspaceFiles.normalize("café/naïve.json") == "caf_/na_ve.json")
    }

    @Test func rejectedForms() {
        for path in ["", "data/", "../x", "a/../b", "a\\b", "a\u{0}b", "a\nb", "/", "./", ".app2-write-x"] {
            #expect(WorkspaceFiles.normalize(path) == nil, "\(path) should be rejected")
        }
        #expect(WorkspaceFiles.normalize(String(repeating: "a", count: 513)) == nil)
        #expect(WorkspaceFiles.normalize(String(repeating: "a", count: 256)) == nil)
        #expect(WorkspaceFiles.normalize(Array(repeating: "a", count: 17).joined(separator: "/")) == nil)
        #expect(WorkspaceFiles.normalize(Array(repeating: "a", count: 16).joined(separator: "/")) != nil)
    }

    @Test func symbolicLinksAreRefused() throws {
        let root = try temporaryDirectory()
        let outside = try temporaryDirectory()
        try FileManager.default.createSymbolicLink(at: root.appendingPathComponent("link"), withDestinationURL: outside)
        guard case .invalid = WorkspaceFiles.resolve(root: root, rawPath: "link/secret.txt") else {
            Issue.record("link was followed"); return
        }
        let bridge = BridgeWorkspaceFiles(root: root)
        #expect(!bridge.writeText("link/secret.txt", "x"))
        #expect(!FileManager.default.fileExists(atPath: outside.appendingPathComponent("secret.txt").path))
    }
}

@Suite struct BridgeFileTests {
    @Test func textAndBinaryRoundTrip() throws {
        let root = try temporaryDirectory()
        let files = BridgeWorkspaceFiles(root: root)
        #expect(files.writeText("data/a.json", "{\"é\":1}"))
        #expect(files.readText("data/a.json") == "{\"é\":1}")
        #expect(files.readText("missing.json") == "")
        #expect(files.exists("data/a.json"))
        let png = Data([0x89, 0x50, 0x4E, 0x47, 0, 1, 2, 255])
        #expect(files.writeBase64("img/p.png", "data:image/png;base64," + png.base64EncodedString()))
        #expect(try Data(contentsOf: root.appendingPathComponent("img/p.png")) == png)
        #expect(files.readBase64("img/p.png") == png.base64EncodedString())
        // MIME-style base64 with line breaks and without padding.
        #expect(files.writeBase64("b.bin", "AAEC\nAw"))
        #expect(try Data(contentsOf: root.appendingPathComponent("b.bin")) == Data([0, 1, 2, 3]))
        #expect(!files.writeBase64("c.bin", ""))
        let names = files.list().map(\.relativePath)
        #expect(names == ["b.bin", "data/a.json", "img/p.png"])
        #expect(files.delete("img/p.png"))
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent("img").path), "empty parent removed")
        #expect(!files.delete("img/p.png"))
    }

    @Test func listJSONMatchesAndroidShape() throws {
        let root = try temporaryDirectory()
        let files = BridgeWorkspaceFiles(root: root)
        #expect(files.writeText("x.txt", "abc"))
        let parsed = try #require(JSON.parse(files.listJSON()) as? [[String: Any]])
        #expect(parsed.count == 1)
        #expect(parsed[0]["name"] as? String == "x.txt")
        #expect((parsed[0]["size"] as? NSNumber)?.intValue == 3)
        #expect(parsed[0]["lastModified"] is NSNumber)
    }

    @Test func failedWriteKeepsPreviousFile() throws {
        let root = try temporaryDirectory()
        let files = BridgeWorkspaceFiles(root: root)
        #expect(files.writeText("a/b.txt", "old"))
        try FileManager.default.createDirectory(at: root.appendingPathComponent("a/b.txt.dir"), withIntermediateDirectories: true)
        #expect(!files.writeText("a/b.txt.dir", "new"))
        #expect(files.readText("a/b.txt") == "old")
        let leftovers = try FileManager.default.contentsOfDirectory(atPath: root.appendingPathComponent("a").path)
        #expect(!leftovers.contains { $0.hasPrefix(WorkspaceFiles.temporaryPrefix) })
    }
}

@Suite struct ZipTests {
    @Test func writeReadRoundTripWithDeflate() throws {
        let dir = try temporaryDirectory()
        let archive = dir.appendingPathComponent("a.zip")
        let big = Data(String(repeating: "hello world ", count: 5000).utf8)
        let writer = try ZipWriter(url: archive)
        try writer.add(name: "index.html", data: Data("<h1>x</h1>".utf8))
        try writer.add(name: "data/big.txt", data: big)
        try writer.add(name: "empty.txt", data: Data())
        try writer.finish()
        let reader = try ZipReader(url: archive)
        #expect(reader.entries.map(\.name) == ["index.html", "data/big.txt", "empty.txt"])
        #expect(reader.entries[1].method == 8)
        #expect(try reader.extract(reader.entries[1]) == big)
        #expect(try reader.extract(reader.entries[2]) == Data())
    }

    @Test func readsSystemZipArchives() throws {
        // /usr/bin/zip is an independent implementation (Info-ZIP) with data descriptors off.
        let dir = try temporaryDirectory()
        let source = dir.appendingPathComponent("src")
        try FileManager.default.createDirectory(at: source.appendingPathComponent("js"), withIntermediateDirectories: true)
        try Data("<p>hi</p>".utf8).write(to: source.appendingPathComponent("index.html"))
        try Data(String(repeating: "console.log(1);\n", count: 300).utf8).write(to: source.appendingPathComponent("js/app.js"))
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/zip")
        process.currentDirectoryURL = source
        process.arguments = ["-qr", dir.appendingPathComponent("sys.zip").path, "."]
        try process.run(); process.waitUntilExit()
        let out = dir.appendingPathComponent("out")
        let files = try WorkspacePackage.extract(archive: dir.appendingPathComponent("sys.zip"), to: out)
        #expect(Set(files) == ["index.html", "js/app.js"])
        #expect(SubappRepository.sameFiles(source, out))
    }

    @Test func unsafePathsAreRejected() throws {
        let dir = try temporaryDirectory()
        for name in ["../evil.txt", "/abs.txt", "a/../../b", "a\\b", "a//b"] {
            let archive = dir.appendingPathComponent("\(UUID().uuidString).zip")
            let writer = try ZipWriter(url: archive)
            try writer.add(name: name, data: Data("x".utf8))
            try writer.finish()
            #expect(throws: ZipError.self) { try WorkspacePackage.extract(archive: archive, to: dir.appendingPathComponent(UUID().uuidString)) }
        }
        #expect(!FileManager.default.fileExists(atPath: dir.deletingLastPathComponent().appendingPathComponent("evil.txt").path))
    }

    @Test func limitsAreEnforced() throws {
        let dir = try temporaryDirectory()
        let archive = dir.appendingPathComponent("big.zip")
        let writer = try ZipWriter(url: archive)
        try writer.add(name: "index.html", data: Data(count: 9 * 1024 * 1024))
        try writer.finish()
        #expect(throws: ZipError.self) { try WorkspacePackage.extract(archive: archive, to: dir.appendingPathComponent("o")) }

        let many = dir.appendingPathComponent("many.zip")
        let w2 = try ZipWriter(url: many)
        for i in 0..<1025 { try w2.add(name: "f\(i).txt", data: Data()) }
        try w2.finish()
        #expect(throws: ZipError.self) { try WorkspacePackage.extract(archive: many, to: dir.appendingPathComponent("o2")) }
    }

    @Test func macMetadataIsSkipped() throws {
        let dir = try temporaryDirectory()
        let archive = dir.appendingPathComponent("m.zip")
        let writer = try ZipWriter(url: archive)
        try writer.add(name: "index.html", data: Data("x".utf8))
        try writer.add(name: "__MACOSX/._index.html", data: Data("junk".utf8))
        try writer.add(name: ".DS_Store", data: Data("junk".utf8))
        try writer.finish()
        let files = try WorkspacePackage.extract(archive: archive, to: dir.appendingPathComponent("o"))
        #expect(files == ["index.html"])
    }
}

@Suite struct RepositoryTests {
    @Test func firstLaunchSeedsStarterWithStableIdentity() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        let records = try repository.ensureInitialized()
        #expect(records.count == 1)
        let app = records[0]
        #expect(LibraryIndex.validId(app.id))
        #expect(SubappRepository.sameFiles(starterTemplate, app.workspace))
        #expect(SubappMetadata.load(workspace: app.workspace).name == "Starter Demo")
        #expect(WorkspaceHistory(appDirectory: app.directory).initialSnapshot() != nil)
        // A second start keeps the same identity and does not seed again.
        let again = try SubappRepository(root: root, starterTemplate: starterTemplate).ensureInitialized()
        #expect(again == records)
    }

    @Test func importCreatesNewAppAndDeleteClearsIt() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        let starter = try repository.ensureInitialized()[0]
        let archive = root.appendingPathComponent("export.zip")
        let all = WorkspaceFiles.regularFiles(starter.workspace).map(\.relativePath)
        try WorkspacePackage.export(workspace: starter.workspace, selected: all, to: archive)
        let imported = try repository.importZip(archive)
        #expect(imported.id != starter.id)
        #expect(SubappRepository.sameFiles(starter.workspace, imported.workspace))
        #expect(try repository.list().map(\.id) == [starter.id, imported.id])
        var deleted: String?
        repository.onDeleted = { deleted = $0 }
        #expect(try repository.delete(starter.id))
        #expect(deleted == starter.id)
        #expect(try repository.list().map(\.id) == [imported.id])
        #expect(!FileManager.default.fileExists(atPath: starter.directory.path))
    }

    @Test func zipWithoutIndexIsRefused() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        _ = try repository.ensureInitialized(seedStarter: false)
        let archive = root.appendingPathComponent("bad.zip")
        let writer = try ZipWriter(url: archive)
        try writer.add(name: "folder/index.html", data: Data("x".utf8))
        try writer.finish()
        #expect(throws: (any Error).self) { try repository.importZip(archive) }
        #expect(try repository.list().isEmpty)
        let leftovers = try FileManager.default.contentsOfDirectory(atPath: root.path).filter { $0 != "index.json" && $0 != "bad.zip" }
        #expect(leftovers.isEmpty)
    }

    @Test func damagedIndexIsNeverReplaced() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        let app = try repository.ensureInitialized()[0]
        try Data("[\"\(app.id)\", broken".utf8).write(to: root.appendingPathComponent("index.json"))
        #expect(throws: (any Error).self) { try repository.createStarter() }
        let recovered = try repository.recoverLibrary()
        #expect(recovered.map(\.id) == [app.id])
        let damaged = try FileManager.default.contentsOfDirectory(atPath: root.path).filter { $0.hasPrefix("index.damaged-") }
        #expect(damaged.count == 1)
    }

    @Test func interruptedPublicationIsRolledBack() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        _ = try repository.ensureInitialized(seedStarter: false)
        let orphan = UUID().uuidString.lowercased()
        try FileManager.default.createDirectory(at: root.appendingPathComponent("\(orphan)/workspace"), withIntermediateDirectories: true)
        try JSONSerialization.data(withJSONObject: [orphan]).write(to: root.appendingPathComponent("publication-journal.json"))
        _ = try SubappRepository(root: root, starterTemplate: starterTemplate).ensureInitialized()
        #expect(!FileManager.default.fileExists(atPath: root.appendingPathComponent(orphan).path))
    }
}

@Suite struct HistoryTests {
    @Test func snapshotsRestoreTextAndKeepBinary() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        let app = try repository.ensureInitialized()[0]
        let history = WorkspaceHistory(appDirectory: app.directory)
        let files = WorkspaceFiles(root: app.workspace)
        let photo = Data([0xFF, 0xD8, 0xFF, 0x00, 0x80])
        try files.writeBytes("photo.jpg", photo)
        let before = try #require(history.saveSnapshot(label: "before"))
        #expect(before.files["photo.jpg"] == nil)
        try files.writeText("index.html", "changed")
        try files.writeText("extra.js", "new file")
        try history.restore(snapshotId: before.id)
        #expect(try files.readText("index.html") == (try String(contentsOf: starterTemplate.appendingPathComponent("index.html"), encoding: .utf8)))
        #expect(!FileManager.default.fileExists(atPath: app.workspace.appendingPathComponent("extra.js").path))
        #expect(try files.readBytes("photo.jpg") == photo)
        // The pre-restore snapshot holds the changed version.
        #expect(try history.userSnapshots().first?.files["index.html"] == "changed")
    }

    @Test func retentionIsBounded() throws {
        let root = try temporaryDirectory()
        let app = try SubappRepository(root: root, starterTemplate: starterTemplate).ensureInitialized()[0]
        let history = WorkspaceHistory(appDirectory: app.directory, maxSnapshots: 2)
        for i in 0..<5 {
            try WorkspaceFiles(root: app.workspace).writeText("n.txt", "\(i)")
            #expect(history.saveSnapshot() != nil)
        }
        #expect(try history.userSnapshots().count == 2)
        #expect(try history.snapshots().count == 3)
    }
}

@Suite struct BackupTests {
    @Test func backupRestoresAsNewCopies() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        let app = try repository.ensureInitialized()[0]
        try WorkspaceFiles(root: app.workspace).writeBytes("photo.jpg", Data([1, 2, 3, 0, 255]))
        let archive = root.appendingPathComponent("backup.zip")
        try repository.backupAll(to: archive)
        let restored = try repository.restoreBackup(archive)
        #expect(restored.count == 1)
        #expect(restored[0].id != app.id)
        #expect(SubappRepository.sameFiles(app.workspace, restored[0].workspace))
        #expect(try repository.list().count == 2)
    }

    @Test func tamperedBackupIsRejected() throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root, starterTemplate: starterTemplate)
        _ = try repository.ensureInitialized()
        let manifest: [String: Any] = ["format": "app2-subapps", "version": 1, "apps": [[
            "directory": "apps/0",
            "files": [["path": "index.html", "size": 1, "sha256": String(repeating: "0", count: 64)],
                      ["path": "manifest.json", "size": 2, "sha256": SubappBackupArchive.sha256(Data("{}".utf8))]],
        ]]]
        let archive = root.appendingPathComponent("bad.zip")
        let writer = try ZipWriter(url: archive)
        try writer.add(name: "backup.json", data: try JSONSerialization.data(withJSONObject: manifest))
        try writer.add(name: "apps/0/index.html", data: Data("x".utf8))
        try writer.add(name: "apps/0/manifest.json", data: Data("{}".utf8))
        try writer.finish()
        #expect(throws: (any Error).self) { try repository.restoreBackup(archive) }
        #expect(try repository.list().count == 1)
    }
}

final class FakeNotifications: NotificationHost {
    var systemAuthorized = true
    var grantAnswer = true
    var posted: [(String, Int32)] = []
    var scheduled: [(String, Int32, Int64)] = []
    var asks = 0
    func requestSystemAuthorization(completion: @escaping (Bool) -> Void) { completion(systemAuthorized) }
    func askGrant(appId: String, completion: @escaping (Bool) -> Void) { asks += 1; completion(grantAnswer) }
    func post(appId: String, id: Int32, title: String, message: String) -> Bool { posted.append((appId, id)); return true }
    func schedule(appId: String, id: Int32, atMillis: Int64, title: String, message: String) -> Bool { scheduled.append((appId, id, atMillis)); return true }
    func cancelScheduled(appId: String, id: Int32) { scheduled.removeAll { $0.0 == appId && $0.1 == id } }
    func cancelDelivered(appId: String, id: Int32) {}
    func openSettings() -> Bool { true }
}

@Suite struct StorageBridgeTests {
    func makeBridge() throws -> (StorageBridge, SubappRecord, SubappGrants, FakeNotifications) {
        let root = try temporaryDirectory()
        let app = try SubappRepository(root: root, starterTemplate: starterTemplate).ensureInitialized()[0]
        let grants = SubappGrants(file: root.appendingPathComponent("grants.json"))
        let notifications = FakeNotifications()
        let bridge = StorageBridge(record: app, grants: grants, notifications: notifications, storageDirectory: root, log: { _ in })
        return (bridge, app, grants, notifications)
    }

    func value(_ response: String) -> Any? { (JSON.object(response)?["ok"] as? Bool == true) ? JSON.object(response)?["value"] : nil }

    @Test func argumentValidationMatchesAndroid() throws {
        let (bridge, _, _, _) = try makeBridge()
        #expect(JSON.object(bridge.call(method: "readFile", argsJSON: "[null]"))?["ok"] as? Bool == false)
        #expect(JSON.object(bridge.call(method: "loadState", argsJSON: "[\"k\"]"))?["ok"] as? Bool == false)
        #expect(JSON.object(bridge.call(method: "nope", argsJSON: "[]"))?["error"] as? String == "Method not found")
        // Strings accept numbers and booleans in their JSON text form.
        #expect(value(bridge.call(method: "saveState", argsJSON: "[42, true]")) as? Bool == true)
        #expect(value(bridge.call(method: "loadState", argsJSON: "[\"42\", \"\"]")) as? String == "true")
        #expect(value(bridge.call(method: "setSelectionMenuSuppressed", argsJSON: "[1]")) == nil)
    }

    @Test func stateIsPerAppAndSurvivesReload() throws {
        let (bridge, app, grants, notifications) = try makeBridge()
        #expect(value(bridge.call(method: "saveState", argsJSON: "[\"demo.accent\", \"#ff0000\"]")) as? Bool == true)
        let reloaded = StorageBridge(record: app, grants: grants, notifications: notifications, storageDirectory: app.directory, log: { _ in })
        #expect(value(reloaded.call(method: "loadState", argsJSON: "[\"demo.accent\", \"#3b82f6\"]")) as? String == "#ff0000")
        #expect(value(reloaded.call(method: "loadState", argsJSON: "[\"other\", \"fallback\"]")) as? String == "fallback")
    }

    @Test func notificationsNeedTheSubappGrant() throws {
        let (bridge, app, grants, notifications) = try makeBridge()
        notifications.grantAnswer = false
        #expect(value(bridge.call(method: "showNotification", argsJSON: "[\"t\", \"m\"]")) as? Bool == false)
        #expect(value(bridge.call(method: "showNotification", argsJSON: "[\"t\", \"m\"]")) as? Bool == false)
        #expect(notifications.asks == 1, "asks once per page load")
        #expect(!grants.isGranted(app.id, .notifications))
        bridge.pageStarted()
        notifications.grantAnswer = true
        #expect(value(bridge.call(method: "requestNotificationPermission", argsJSON: "[]")) as? Bool == false)
        #expect(grants.isGranted(app.id, .notifications))
        #expect(value(bridge.call(method: "hasNotificationPermission", argsJSON: "[]")) as? Bool == true)
        let future = String(Int64(Date().timeIntervalSince1970 * 1000) + 60_000)
        #expect(value(bridge.call(method: "scheduleNotification", argsJSON: "[7, \"\(future)\", \"t\", \"m\"]")) as? Bool == true)
        #expect(notifications.scheduled.first?.1 == 7)
        #expect(value(bridge.call(method: "scheduleNotification", argsJSON: "[8, \"1000\", \"t\", \"m\"]")) as? Bool == false)
        // Int arguments saturate like the Java bridge.
        #expect(value(bridge.call(method: "showNotificationWithId", argsJSON: "[1e12, \"t\", \"m\"]")) as? Bool == true)
        #expect(notifications.posted.last?.1 == Int32.max)
    }

    @Test func replacementFencesOldPages() throws {
        let (bridge, app, _, _) = try makeBridge()
        #expect(bridge.writeFile("data/x.json", "1"))
        try WorkspaceOperations.shared.run(app.workspace, replacement: true) {
            #expect(!bridge.writeFile("data/x.json", "2"), "busy during operation")
        }
        #expect(!bridge.writeFile("data/x.json", "3"), "stale generation after replacement")
        bridge.pageStarted()
        #expect(bridge.writeFile("data/x.json", "4"))
        #expect(bridge.readFile("data/x.json") == "4")
    }
}
