import AppAppCore
import Foundation
import Testing
import WebKit
@testable import AppAppRuntime

private let lingomageRoot: URL? = {
    if let value = ProcessInfo.processInfo.environment["LINGOMAGE_ROOT"], !value.isEmpty {
        return URL(fileURLWithPath: value, isDirectory: true)
    }
    return URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("lingomage", isDirectory: true)
}()

/// A tiny AppAI implementation exercises the real LingoMage JS client and the iOS channel wire shape.
@MainActor
private final class LingoMageAIChannel: RuntimeChannel {
    let name = "AppAI"

    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard let request = (try? JSONSerialization.jsonObject(with: Data(message.utf8))) as? [String: Any],
              let id = request["id"] as? String, let action = request["action"] as? String else { return }
        let data: Any
        switch action {
        case "capabilities": data = ["sessions": 1, "idle": "visible", "maxOutputUnits": 1000, "settings": ["ai"]]
        case "openSettings": data = true
        case "providers": data = ["providers": [["id": "openrouter", "name": "OpenRouter", "connected": true]]]
        case "models": data = ["models": [["id": "test-model", "name": "Test model", "reasoningLevels": []]]]
        case "start": data = "request-smoke-1"
        case "result": data = "A completed test answer."
        default:
            reply(Self.response(id, type: "error", data: ["code": "invalid_request", "message": "Unsupported AI command."]))
            return
        }
        reply(Self.response(id, type: "result", data: data))
    }

    private static func response(_ id: String, type: String, data: Any) -> String {
        let value: [String: Any] = ["id": id, "type": type, "data": data]
        let bytes = (try? JSONSerialization.data(withJSONObject: value)) ?? Data("{}".utf8)
        return String(decoding: bytes, as: UTF8.self)
    }
}

@MainActor
@Suite(.serialized) struct LingoMageRuntimeTests {
    @Test(.enabled(if: lingomageRoot.map { FileManager.default.fileExists(atPath: $0.appendingPathComponent("manifest.json").path) } ?? false))
    func lingoMageRunsAgainstNativeAIReaderAndStorageBridges() async throws {
        let root = try temporaryDirectory()
        let source = lingomageRoot!
        let workspace = root.appendingPathComponent("lingomage-source", isDirectory: true)
        try FileManager.default.createDirectory(at: workspace, withIntermediateDirectories: true)

        // Match the generator's managed/seed split without touching the developer's learner data.
        let input = WorkspaceFiles(root: source)
        let staged = WorkspaceFiles(root: workspace)
        let manifestData = try input.readBytes("manifest.json")
        let manifest = try #require(try JSONSerialization.jsonObject(with: manifestData) as? [String: Any])
        let update = try #require(manifest["app2Update"] as? [String: Any])
        let managed = try #require(update["managedFiles"] as? [String])
        let seedDefaults = try #require(update["seedDefaults"] as? [String: Any])
        for path in managed {
            try staged.writeBytes(path, input.readBytes(path))
        }
        for (path, value) in seedDefaults {
            try staged.writeBytes(path, JSONSerialization.data(withJSONObject: value))
        }
        let app = try StandaloneWorkspace.open(payload: workspace, root: root)
        let grants = SubappGrants(file: root.appendingPathComponent("grants.json"))
        let session = RuntimeSession(record: app, grants: grants, notifications: nil, storageDirectory: root,
                                     channels: [LingoMageAIChannel(), TextRecognitionChannel()])
        _ = await session.makeWebView()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            var resumed = false
            session.onPageFinished = { _ in
                if !resumed { resumed = true; continuation.resume() }
            }
            session.load()
            DispatchQueue.main.asyncAfter(deadline: .now() + 30) {
                if !resumed { resumed = true; continuation.resume(throwing: CancellationError()) }
            }
        }

        #expect(try await waitFor(session, "document.title.includes('LingoMage')") != nil)
        let ready = try await session.evaluateAsync("import('./js/main.js').then(() => 'ready').catch(e => String(e) + ' ' + e.stack)")
        #expect(ready as? String == "ready")
        #expect(try await waitFor(session, "!!document.querySelector('[data-view=library]')") as? Bool == true)
        _ = try await session.evaluate("document.querySelector('[data-view=library]').click();true")
        #expect(try await waitFor(session, "document.getElementById('view-library').classList.contains('active')") as? Bool == true)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.isNative)") as? Bool == true)
        #expect(try await session.evaluate("typeof window.AndroidStorage.writeFile") as? String == "function")

        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.ai.settingsSupported())") as? Bool == true)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.ai.openSettings())") as? Bool == true)
        // AI parity: providers/capabilities, request start and persisted result use AppAI messages.
        #expect(try await waitFor(session, "import('./js/bridge.js').then(async b => (await b.ai.providers()).providers[0].id)") as? String == "openrouter")
        #expect(try await waitFor(session, "import('./js/bridge.js').then(async b => (await b.ai.models('openrouter')).models[0].id)") as? String == "test-model")
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.ai.sessions.supported())") as? Bool == true)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.ai.start({providerId:'openrouter',model:'test-model',input:'smoke'}))") as? String == "request-smoke-1")
        #expect(try await waitFor(session, "import('./js/bridge.js').then(async b => (await b.ai.result('request-smoke-1')).value)") as? String == "A completed test answer.")

        // Photo import on iPhone: LingoMage's bridge reaches Vision through AppTextRecognition and gets lines back.
        #expect(try await waitFor(session, "import('./js/bridge.js').then(async b => (await b.textRecognition.availability()).available)") as? Bool == true)
        let page = try pagePNG(["Es war einmal ein Fuchs"])
        let read = try await waitFor(session, "import('./js/bridge.js').then(async b => (await b.textRecognition.recognize({image:{mimeType:'image/png',data:'\(page)'}})).lines.map(l => l.text).join('|'))", timeout: 60)
        #expect(read as? String == "Es war einmal ein Fuchs")
        let refused = try await session.evaluateAsync("import('./js/bridge.js').then(b => b.textRecognition.recognize({image:{mimeType:'image/gif',data:'AA=='}})).then(() => 'resolved', e => e.code)")
        #expect(refused as? String == "invalid_request")

        // Reader persistence uses LingoMage's own workspace store; exercise text, binary and prefs
        // through its real bridge module, then verify the exact files the native bridge wrote.
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.writeFile('data/stories.json',[{id:'smoke-story'}]))") as? Bool == true)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.savePref('smoke.reader','chapter-2'))") as? Bool == true)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.writeFileBase64('data/stories.json','AQIDBA=='))") as? Bool == true)
        #expect(try await session.evaluate("window.AndroidStorage.readFileBase64('data/stories.json')") as? String == "AQIDBA==")
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.writeFile('data/stories.json',[{id:'smoke-story'}]))") as? Bool == true)
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.readFile('data/stories.json'))") as? String == "[{\"id\":\"smoke-story\"}]")
        #expect(try await waitFor(session, "import('./js/bridge.js').then(b => b.loadPref('smoke.reader',''))") as? String == "chapter-2")
        #expect(try Data(contentsOf: app.workspace.appendingPathComponent("data/stories.json")) == Data("[{\"id\":\"smoke-story\"}]".utf8))
    }
}
