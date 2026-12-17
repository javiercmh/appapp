import Foundation
import Testing
@testable import AppAppCore

/// A fake GitHub API serving one repository with a `site/` subfolder.
func fakeGitHub(files: [String: String], commit: String = String(repeating: "a", count: 40)) -> GitHubFolderImporter.Fetch {
    return { url, limit, _ in
        let s = url.absoluteString
        func json(_ v: Any) -> Data { try! JSONSerialization.data(withJSONObject: v) }
        if s == "https://api.github.com/repos/me/demo" { return json(["default_branch": "main"]) }
        if s == "https://api.github.com/repos/me/demo/commits/main" { return json(["sha": commit, "commit": ["tree": ["sha": "root"]]]) }
        if s == "https://api.github.com/repos/me/demo/git/trees/root" { return json(["tree": [["path": "site", "type": "tree", "sha": "site"]]]) }
        if s == "https://api.github.com/repos/me/demo/git/trees/site?recursive=1" {
            var tree: [[String: Any]] = files.map { ["path": $0.key, "type": "blob", "mode": "100644", "size": $0.value.utf8.count] }
            tree.append(["path": "link", "type": "blob", "mode": "120000", "size": 4])
            tree.append(["path": "js", "type": "tree"])
            return json(["tree": tree, "truncated": false])
        }
        let prefix = "https://raw.githubusercontent.com/me/demo/\(commit)/site/"
        if s.hasPrefix(prefix), let content = files[String(s.dropFirst(prefix.count)).removingPercentEncoding!] {
            let data = Data(content.utf8)
            if data.count > limit { throw GitHubFolderImporter.Failure("too large") }
            return data
        }
        throw GitHubFolderImporter.Failure("unexpected \(s)")
    }
}

@Suite struct GitHubImportTests {
    @Test func parsesRepositoryAndFolderLinks() throws {
        #expect(try GitHubFolderImporter.parse("https://github.com/me/demo") == .init(owner: "me", repo: "demo", branch: "", path: ""))
        #expect(try GitHubFolderImporter.parse("https://github.com/me/demo.git") == .init(owner: "me", repo: "demo", branch: "", path: ""))
        #expect(try GitHubFolderImporter.parse("https://github.com/me/demo/tree/dev/apps/x") == .init(owner: "me", repo: "demo", branch: "dev", path: "apps/x"))
        for bad in ["http://github.com/me/demo", "https://gitlab.com/me/demo", "https://github.com/me", "https://github.com/me/demo/blob/main/x",
                    "https://github.com/me/demo/tree/main/../x", "https://user:pw@github.com/me/demo"] {
            #expect(throws: (any Error).self) { try GitHubFolderImporter.parse(bad) }
        }
    }

    @Test func importsPinnedFolderAsNewApp() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: nil)
        _ = try repository.ensureInitialized(seedStarter: false)
        let files = ["index.html": "<h1>hi</h1>", "js/app.js": "console.log(1)", "manifest.json": "{\"name\":\"Remote\"}"]
        let app = try await repository.importGitHub("https://github.com/me/demo/tree/main/site", temporaryDirectory: root, fetch: fakeGitHub(files: files))
        #expect(Set(WorkspaceFiles.regularFiles(app.workspace).map(\.relativePath)) == Set(files.keys))
        #expect(!FileManager.default.fileExists(atPath: app.workspace.appendingPathComponent("link").path), "symbolic links are skipped")
        let provenance = try String(contentsOf: app.directory.appendingPathComponent("import-source.json"), encoding: .utf8)
        #expect(provenance.contains(String(repeating: "a", count: 40)))
        #expect(SubappMetadata.load(workspace: app.workspace).name == "Remote")
    }

    @Test func folderWithoutIndexIsRefused() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: nil)
        _ = try repository.ensureInitialized(seedStarter: false)
        await #expect(throws: (any Error).self) {
            _ = try await repository.importGitHub("https://github.com/me/demo/tree/main/site", temporaryDirectory: root, fetch: fakeGitHub(files: ["a.txt": "x"]))
        }
        #expect(try repository.list().isEmpty)
    }
}
