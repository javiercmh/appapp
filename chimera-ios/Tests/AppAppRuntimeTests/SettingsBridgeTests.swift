import Foundation
import Testing
@testable import AppAppCore
@testable import AppAppRuntime

private final class MemoryStore: AIServiceStore {
    var exposure = "chatgpt"
    var openRouterKey: String?
    var allowPaidOpenRouter = false
    var customBaseURL: String?
    var customKey: String?
    var disabledProviders: Set<String> = []
    var models: [String: [String]] = [:]
    func allowedModels(_ providerId: String) -> [String]? { models[providerId] }
    func saveKey(_ key: String, url: String?, provider: String) -> Bool {
        if provider == "custom" { customKey = key; customBaseURL = url } else { openRouterKey = key }
        return true
    }
    func removeKey(_ provider: String) -> Bool {
        if provider == "custom" { customKey = nil; customBaseURL = nil } else { openRouterKey = nil }
        return true
    }
    func setAllowPaid(_ allow: Bool) { allowPaidOpenRouter = allow }
    func setExposure(_ exposure: String) { self.exposure = exposure }
    func setDisabledProviders(_ providers: Set<String>) { disabledProviders = providers }
    func setAllowedModels(_ models: [String]?, provider: String) { self.models[provider] = models }
}

private final class StoredProvider: AIProvider {
    let id: String
    let name: String
    unowned let store: MemoryStore
    init(_ id: String, _ store: MemoryStore) { self.id = id; name = id; self.store = store }
    var connected: Bool { (id == "custom" ? store.customKey : store.openRouterKey) != nil }
    func models() async throws -> [AIModel] { ["a", "b"].map { AIModel(id: $0, name: $0, reasoningLevels: []) } }
    func generate(model: String, instructions: String, input: String, effort: String?) async throws -> String { "ok" }
}

@MainActor
private final class Consent {
    var withdrawals = 0
}

@MainActor
private final class FakeSettingsHost: SettingsHost {
    var settingsProviders: [[String: Any]] = []
    var activeProvider = "combined"
    var aiGranted = false
    var aiActive = false
    var notificationsAllowed = true
    var exported: Data?
    var toChoose: Data?
    func themeChanged(_ theme: String) {}
    func openNotificationSettings(returned: @escaping () -> Void) -> Bool { true }
    func exportBackup(_ data: Data, completion: @escaping (Result<String?, Error>) -> Void) -> Bool {
        exported = data
        completion(.success("Backup.json"))
        return true
    }
    func chooseBackup(completion: @escaping (Result<Data?, Error>) -> Void) -> Bool {
        completion(.success(toChoose))
        return true
    }
}

@MainActor
@Suite struct SettingsBridgeTests {
    @Test func servicesDeriveExposureAndWithdrawConsent() async throws {
        let store = MemoryStore()
        let engine = AIEngine(credentials: store, providers: [StoredProvider("openrouter", store), StoredProvider("custom", store)])
        let consent = Consent()
        let services = AIServiceList(engine: engine, store: store, verify: { _, key, _ in
            if key == "bad" { throw AIFailure("authentication", "Wrong key.") }
        }, revokeConsent: { consent.withdrawals += 1; return true }, changed: {})

        // A service that was never added is not listed, except the one that only needs a key.
        #expect((services.list()["services"] as? [[String: Any]])?.map { $0["id"] as? String } == ["openrouter"])
        await #expect(throws: AIFailure.self) { try await services.saveKey("openrouter", key: "bad", url: nil) }
        #expect(store.openRouterKey == nil && consent.withdrawals == 0)

        _ = try await services.saveKey("openrouter", key: "k", url: nil)
        #expect(store.exposure == "openrouter")
        var before = consent.withdrawals
        _ = try await services.saveKey("custom:new", key: "k", url: "https://example.invalid/v1")
        #expect(store.exposure == "combined" && consent.withdrawals > before)

        before = consent.withdrawals
        try services.setModels("custom", ["a"])
        #expect(consent.withdrawals == before)
        #expect(try await engine.models("combined").count == 3)

        try services.setEnabled("openrouter", false)
        #expect(store.exposure == "custom" && consent.withdrawals > before)
        #expect(try await engine.models("custom").map(\.id) == ["a"])
        #expect(throws: AIFailure.self) { try engine.route("custom", "b") }

        before = consent.withdrawals
        try services.disconnect("custom")
        #expect(store.customKey == nil && consent.withdrawals > before)
        #expect(throws: AIFailure.self) { try services.disconnect("gemini") }
    }

    @Test func nothingIsSentWhenTheWithdrawalCannotBeSaved() async throws {
        let store = MemoryStore()
        store.openRouterKey = "k"
        store.exposure = "openrouter"
        let engine = AIEngine(credentials: store, providers: [StoredProvider("openrouter", store)])
        let services = AIServiceList(engine: engine, store: store, verify: { _, _, _ in }, revokeConsent: { false }, changed: {})

        #expect(throws: AIFailure.self) { try services.setEnabled("openrouter", false) }
        #expect(store.disabledProviders.isEmpty)
        // Switched off before this launch, with the old choice still stored.
        store.disabledProviders = ["openrouter"]
        services.refreshExposure()
        #expect(store.exposure == "openrouter")
        #expect(throws: AIFailure.self) { try engine.route("openrouter", "a") }
    }

    @Test func backupAndRestoreThroughTheBridge() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let payload = WorkspaceFiles(root: root.appendingPathComponent("payload"))
        try payload.writeText("manifest.json", #"{"app2Update":{"appId":"org.example.demo","seedFiles":["data/stories.json"]}}"#)
        try payload.writeText("index.html", "<!doctype html>")
        try payload.writeText("data/stories.json", "[]")
        let record = try StandaloneWorkspace.open(payload: payload.root, root: root)
        let files = WorkspaceFiles(root: record.workspace)
        try files.writeText("data/stories.json", "[1]")

        let host = FakeSettingsHost()
        let channel = SettingsChannel(record: record, host: host)
        let session = RuntimeSession(record: record, notifications: FakeSystemNotifications(), storageDirectory: root, channels: [channel])
        func send(_ action: String, _ options: [String: Any], reply: @escaping (String) -> Void) {
            channel.receive(JSON.string(["id": "1", "action": action, "options": options])!, session: session, reply: reply)
        }
        func call(_ action: String, _ options: [String: Any]) async -> [String: Any] {
            JSON.object(await withCheckedContinuation { done in send(action, options) { done.resume(returning: $0) } }) ?? [:]
        }
        func value(_ action: String, _ options: [String: Any] = [:]) async -> [String: Any] { await call(action, options)["value"] as? [String: Any] ?? [:] }
        func code(_ action: String, _ options: [String: Any] = [:]) async -> String? { (await call(action, options)["error"] as? [String: Any])?["code"] as? String }

        #expect(await value("status")["dataBackup"] as? Bool == true)
        #expect(await code("provider") == "unavailable")
        #expect(await code("backup") == "unavailable")
        #expect(await value("exportData")["saved"] as? Bool == true)
        #expect(await value("chooseRestore")["cancelled"] as? Bool == true)

        host.toChoose = Data(String(decoding: host.exported!, as: UTF8.self).replacingOccurrences(of: "org.example.demo", with: "other").utf8)
        #expect(await code("chooseRestore") == "wrong_app")

        try files.writeText("data/stories.json", "[2]")
        host.toChoose = host.exported
        host.aiActive = true
        #expect(await code("chooseRestore") == "ai_active")
        host.aiActive = false
        let token = try #require(await value("chooseRestore")["token"] as? String)
        #expect(await code("applyRestore", ["token": "stale"]) == "expired")
        // A second call while the workspace is being replaced is refused.
        var restored = ""
        send("applyRestore", ["token": token]) { restored = $0 }
        #expect(await code("exportData") == "busy")
        while restored.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
        #expect((JSON.object(restored)?["value"] as? [String: Any])?["restored"] as? Bool == true)
        #expect(try files.readText("data/stories.json") == "[1]")
        #expect(await value("restoreResult")["restored"] as? Bool == true)
        #expect(await value("restoreResult")["none"] as? Bool == true)
    }
}
