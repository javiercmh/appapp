import AppAppCore
import Foundation
import Testing
import WebKit
@testable import AppAppRuntime

let starterTemplate = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    .appendingPathComponent("app/src/main/assets/starter_template")

func temporaryDirectory() throws -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent("app2-rt-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

/// Loads a subapp in a real WKWebView and waits for its first page.
@MainActor
func launch(_ record: SubappRecord, root: URL, notifications: NotificationHost? = nil) async throws -> RuntimeSession {
    let session = RuntimeSession(record: record, notifications: notifications, storageDirectory: root)
    _ = await session.makeWebView()
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
        var resumed = false
        session.onPageFinished = { _ in if !resumed { resumed = true; continuation.resume() } }
        session.load()
        DispatchQueue.main.asyncAfter(deadline: .now() + 20) { if !resumed { resumed = true; continuation.resume(throwing: CancellationError()) } }
    }
    return session
}

/// Polls a page expression until it is truthy (module scripts run after didFinish in some cases).
@MainActor
func waitFor(_ session: RuntimeSession, _ expression: String, timeout: Double = 10) async throws -> Any? {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if let value = try? await session.evaluateAsync(expression), !(value is NSNull), (value as? Bool) != false, (value as? Int) != 0 { return value }
        try await Task.sleep(nanoseconds: 100_000_000)
    }
    return nil
}

@MainActor
@Suite(.serialized) struct StarterDemoRuntimeTests {
    @Test func starterDemoRunsUnchangedWithPersistentStorage() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: starterTemplate)
        let app = try repository.ensureInitialized()[0]
        let session = try await launch(app, root: root)

        // The starter boots against the native bridge, not its browser fallback.
        #expect(try await waitFor(session, "document.getElementById('entry-count').textContent.startsWith('2')") != nil)
        #expect(try await session.evaluate("typeof window.AndroidStorage.writeFile") as? String == "function")
        #expect(try await session.evaluate("window.AndroidMemory === window.AndroidStorage") as? Bool == true)
        let native = try await waitFor(session, "import('./js/bridge.js').then(b => b.isNative ? 'yes' : 'no')")
        #expect(native as? String == "yes")

        // Add a note through the UI exactly as a user would.
        _ = try await session.evaluate("document.getElementById('note-input').value='Written on iPhone';document.getElementById('btn-save').click();true")
        #expect(try await waitFor(session, "document.getElementById('entry-count').textContent.startsWith('3')") != nil)
        let saved = try String(contentsOf: app.workspace.appendingPathComponent("data/entries.json"), encoding: .utf8)
        #expect(saved.contains("Written on iPhone"))

        // Preferences go through native state, outside the workspace.
        _ = try await session.evaluate("window.AndroidStorage.saveState('demo.accent','#ef4444')")
        session.log.flush()
        let log = try String(contentsOf: app.workspace.appendingPathComponent("app.log"), encoding: .utf8)
        #expect(log.contains("[Starter Demo] Ready"))
        #expect(log.contains("native bridge connected"))

        // A fresh session (as after an app restart) reloads the same data and preference.
        let restarted = try await launch(app, root: root)
        #expect(try await waitFor(restarted, "document.getElementById('entry-count').textContent.startsWith('3')") != nil)
        #expect(try await restarted.evaluate("window.AndroidStorage.loadState('demo.accent','')") as? String == "#ef4444")
        #expect(try await restarted.evaluate("document.getElementById('feed').textContent.includes('Written on iPhone')") as? Bool == true)
    }

    @Test func subappsAreIsolated() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: starterTemplate)
        let a = try repository.ensureInitialized()[0]
        let b = try repository.createStarter()
        let first = try await launch(a, root: root)
        let second = try await launch(b, root: root)

        _ = try await first.evaluate("localStorage.setItem('secret','A'); indexedDB.open('dbA'); window.AndroidStorage.saveState('k','A'); window.AndroidStorage.writeFile('data/only-a.txt','A')")
        #expect(try await second.evaluate("localStorage.getItem('secret')") is NSNull)
        #expect(try await second.evaluate("window.AndroidStorage.loadState('k','none')") as? String == "none")
        #expect(try await second.evaluate("window.AndroidStorage.fileExists('data/only-a.txt')") as? Bool == false)
        #expect(try await first.evaluate("window.origin") as? String == SubappOrigin.origin(a.id))
        #expect(try await second.evaluate("window.origin") as? String == SubappOrigin.origin(b.id))

        // B cannot read A's files through A's origin.
        let crossRead = try await waitFor(second, """
            fetch('\(SubappOrigin.origin(a.id))/data/entries.json').then(r => r.text().then(t => 'read:' + r.status), e => 'blocked')
            """)
        #expect(crossRead as? String == "blocked")

        // localStorage persists for A in its own data store across sessions.
        let again = try await launch(a, root: root)
        #expect(try await waitFor(again, "localStorage.getItem('secret')") as? String == "A")
    }

    @Test func foreignFramesGetNoBridge() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: starterTemplate)
        let app = try repository.ensureInitialized()[0]
        try WorkspaceFiles(root: app.workspace).writeText("frame.html", "<script>parent.postMessage(typeof window.AndroidStorage, '*')</script>")
        let session = try await launch(app, root: root)
        let results = try await waitFor(session, """
            new Promise(resolve => {
              const seen = [];
              addEventListener('message', e => { seen.push(e.data); if (seen.length === 2) resolve(seen.sort().join(',')); });
              for (const sandbox of ['allow-scripts', 'allow-scripts allow-same-origin']) {
                const f = document.createElement('iframe'); f.sandbox = sandbox; f.src = 'frame.html'; document.body.appendChild(f);
              }
            })
            """)
        #expect(results as? String == "object,undefined")
        // A raw prompt with a forged token is rejected without running the method.
        let forged = try await session.evaluate("""
            prompt('\\u0001app2:' + JSON.stringify({t:'0', m:'writeFile', a:['data/forged.txt','x']}))
            """)
        #expect((forged as? String)?.contains("Bridge access denied") == true)
        #expect(!FileManager.default.fileExists(atPath: app.workspace.appendingPathComponent("data/forged.txt").path))
    }

    /// The Swift half of the Android Starter Demo parity test: the same bridge calls, the same answers.
    @Test func parityNotificationsAndHostFeatures() async throws {
        let root = try temporaryDirectory()
        let repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: starterTemplate)
        let app = try repository.ensureInitialized()[0]
        let notifications = FakeSystemNotifications()
        let session = try await launch(app, root: root, notifications: notifications)
        _ = try await session.evaluateAsync("import('./js/bridge.js').then(m => { window.parity = m; return true })")
        #expect(try await session.evaluate("parity.hasNotificationPermission()") as? Bool == true)
        #expect(try await session.evaluate("window.AndroidStorage.showNotification('Parity', 'Same bridge')") as? Bool == true)
        #expect(notifications.posted == 1)
        let features = try await session.evaluate("JSON.stringify(parity.host.capabilities())") as? String
        let answer = try #require(features.flatMap { JSON.object($0) })
        #expect(answer["storage"] as? Bool == true)
        #expect(answer["notifications"] as? Bool == true)
        #expect(answer["exactAlarms"] as? Bool == true)
        #expect(answer["updates"] as? Bool == false)
    }
}

final class FakeSystemNotifications: NotificationHost {
    var systemAuthorized = true
    var posted = 0
    func requestSystemAuthorization(completion: @escaping (Bool) -> Void) { completion(true) }
    func post(appId: String, id: Int32, title: String, message: String) -> Bool { posted += 1; return true }
    func schedule(appId: String, id: Int32, atMillis: Int64, title: String, message: String) -> Bool { true }
    func cancelScheduled(appId: String, id: Int32) {}
    func cancelDelivered(appId: String, id: Int32) {}
    func openSettings() -> Bool { true }
}

@Suite struct OriginPolicyTests {
    @Test func navigationDecisions() {
        let id = "11111111-2222-3333-4444-555555555555"
        let own = URL(string: "app2://\(id).app.local/index.html")!
        #expect(SubappOrigin.decide(url: own, appId: id, mainFrame: true, userActivated: false) == .allow)
        #expect(SubappOrigin.decide(url: URL(string: "https://example.com")!, appId: id, mainFrame: true, userActivated: true) == .external)
        #expect(SubappOrigin.decide(url: URL(string: "https://example.com")!, appId: id, mainFrame: true, userActivated: false) == .block)
        #expect(SubappOrigin.decide(url: URL(string: "app2://other.app.local/")!, appId: id, mainFrame: true, userActivated: true) == .block)
        #expect(SubappOrigin.decide(url: URL(string: "javascript:alert(1)")!, appId: id, mainFrame: true, userActivated: true) == .block)
        #expect(SubappOrigin.decide(url: URL(string: "https://example.com")!, appId: id, mainFrame: false, userActivated: false) == .allow)
    }

    @Test func localHosts() {
        for host in ["localhost", "a.local", "10.0.0.1", "192.168.1.2", "172.20.0.1", "127.0.0.1", "[::1]", "169.254.1.1", "100.64.0.1"] {
            #expect(SubappOrigin.isLocalNetworkHost(host), "\(host)")
        }
        for host in ["example.com", "8.8.8.8", "172.32.0.1"] { #expect(!SubappOrigin.isLocalNetworkHost(host), "\(host)") }
    }
}

@MainActor
@Suite struct ContentRuleTests {
    @Test func ruleListCompiles() async {
        #expect(await RuntimeSession.contentRules() != nil)
    }

    @Test func localHostsAreBlockedWithOrWithoutUserinfo() throws {
        let patterns = try RuntimeSession.blockedURLPatterns.map { try NSRegularExpression(pattern: $0) }
        func blocked(_ url: String) -> Bool {
            patterns.contains { $0.firstMatch(in: url, range: NSRange(url.startIndex..., in: url)) != nil }
        }
        for url in ["http://127.0.0.1/", "http://x@127.0.0.1/", "https://a:b@192.168.1.2:8080/", "ws://x@localhost:9/"] {
            #expect(blocked(url), "\(url)")
        }
        for url in ["https://example.com/", "https://x@example.com/", "https://example.com/?q=@10.0.0.1"] {
            #expect(!blocked(url), "\(url)")
        }
    }
}
