import Foundation
import Testing
@testable import AppAppCore

@Suite struct StandaloneTests {
    private func fixture(_ root: URL) throws -> WorkspaceFiles {
        let bundle = WorkspaceFiles(root: root.appendingPathComponent("payload"))
        try bundle.writeText("manifest.json", #"{"app2Update":{"appId":"org.example.demo","seedFiles":["data/stories.json"]}}"#)
        try bundle.writeText("index.html", "version one")
        try bundle.writeText("data/stories.json", "[]")
        try bundle.writeText("data/dictionary.json", "{}")
        return bundle
    }

    @Test func installUpgradeAndRecovery() throws {
        let root = try temporaryDirectory()
        let bundle = try fixture(root)
        let first = try StandaloneWorkspace.open(payload: bundle.root, root: root)
        let files = WorkspaceFiles(root: first.workspace)
        #expect(try files.readText("data/stories.json") == "[]")
        let bridge = StorageBridge(record: first, notifications: nil, storageDirectory: root, log: { _ in })
        #expect(bridge.writeFile("data/stories.json", "[1]"))
        #expect(!bridge.writeFile("index.html", "changed"))
        #expect(!bridge.deleteFile("data/dictionary.json"))
        #expect(!bridge.writeFile("DATA/dictionary.json", "changed"))
        #expect(!bridge.writeFile("js/other.js", "changed"))
        #expect(bridge.writeFileBase64("photo_1.jpg", "YQ=="))
        try bundle.writeText("index.html", "version two")
        try bundle.writeText("data/dictionary.json", #"{"updated":true}"#)
        let second = try StandaloneWorkspace.open(payload: bundle.root, root: root)
        #expect(first.id == second.id)
        #expect(try files.readText("index.html") == "version two")
        #expect(try files.readText("data/stories.json") == "[1]")
        #expect(try files.readText("photo_1.jpg") == "a")
        #expect(try files.readText("data/dictionary.json") == #"{"updated":true}"#)
        #expect(!bridge.writeFile("data/stories.json", "[]"))
        try FileManager.default.moveItem(at: second.workspace, to: WorkspaceOperations.previous(second.workspace))
        _ = try StandaloneWorkspace.open(payload: bundle.root, root: root)
        #expect(try files.readText("data/stories.json") == "[1]")
    }

    @Test func dataOnlyRestoreAndInvalidBackups() throws {
        let root = try temporaryDirectory()
        let bundle = try fixture(root)
        let record = try StandaloneWorkspace.open(payload: bundle.root, root: root)
        let files = WorkspaceFiles(root: record.workspace)
        try files.writeText("data/stories.json", "[1]")
        let data = try StandaloneWorkspace.backup(record)
        let text = String(decoding: data, as: UTF8.self)
        #expect(!text.contains("index.html"))
        #expect(!text.contains("dictionary.json"))
        try files.writeText("data/stories.json", "[2]")
        for invalid in [text.replacingOccurrences(of: "org.example.demo", with: "another"),
                        text.replacingOccurrences(of: "stories.json", with: "index.html"),
                        text.replacingOccurrences(of: "[1]", with: "{}")] {
            #expect(throws: (any Error).self) { try StandaloneWorkspace.restore(Data(invalid.utf8), to: record) }
            #expect(try files.readText("data/stories.json") == "[2]")
        }
        try files.writeText("data/stories.json", "corrupt")
        try StandaloneWorkspace.restore(data, to: record)
        #expect(try files.readText("data/stories.json") == "[1]")
        #expect(try files.readText("index.html") == "version one")
    }

    @Test func clipboardBridgeReadsAndEnforcesLimit() throws {
        let root = try temporaryDirectory()
        let bundle = try fixture(root)
        let record = try StandaloneWorkspace.open(payload: bundle.root, root: root)
        let bridge = StorageBridge(record: record, notifications: nil, storageDirectory: root, log: { _ in })

        #expect(bridge.call(method: "readClipboardText", argsJSON: "[]").contains(#"\"error\":\"unavailable\""#))
        bridge.readClipboard = { "Hello clipboard" }
        #expect(bridge.call(method: "readClipboardText", argsJSON: "[]").contains("Hello clipboard"))
        bridge.readClipboard = { String(repeating: "a", count: StorageBridge.maxClipboardChars + 1) }
        #expect(bridge.call(method: "readClipboardText", argsJSON: "[]").contains(#"\"error\":\"too_large\""#))
    }
}
