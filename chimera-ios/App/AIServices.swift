import AppAppCore
import AppAppRuntime
import Security
import SwiftUI
import UIKit

/// API keys live in the Keychain (this device only, never in backups or workspaces); choices
/// live in the host settings file.
final class KeychainCredentials: AICredentials {
    let settings: HostSettings
    init(settings: HostSettings) { self.settings = settings }

    var exposure: String { settings.aiExposure }
    var allowPaidOpenRouter: Bool { settings.openRouterAllowPaid }
    var startLimitPerMinute: Int { settings.aiStartLimitPerMinute }
    var openRouterKey: String? { Self.read("openrouter") }
    #if CHIMERA_STANDALONE
    private var connection: [String: String]? {
        guard let value = Self.read("customConnection") else { return nil }
        return try? JSONDecoder().decode([String: String].self, from: Data(value.utf8))
    }
    var customKey: String? { connection?["key"] }
    var customBaseURL: String? { connection?["url"] }
    #else
    var customKey: String? { Self.read("custom") }
    var customBaseURL: String? { settings.string("customBaseURL") }

    #endif

    static let service = (Bundle.main.bundleIdentifier ?? "com.wynh.appapp") + ".ai"

    static func read(_ account: String) -> String? {
        var result: AnyObject?
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                    kSecAttrAccount as String: account, kSecReturnData as String: true]
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    @discardableResult static func write(_ account: String, _ value: String?) -> Bool {
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                    kSecAttrAccount as String: account]
        guard let value, !value.isEmpty else {
            let status = SecItemDelete(query as CFDictionary)
            return status == errSecSuccess || status == errSecItemNotFound
        }
        let attributes: [String: Any] = [kSecValueData as String: Data(value.utf8),
                                         kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        guard status == errSecItemNotFound else { return status == errSecSuccess }
        return SecItemAdd(query.merging(attributes) { _, new in new } as CFDictionary, nil) == errSecSuccess
    }
}

extension Notification.Name {
    static let aiFinished = Notification.Name("app2.ai.finished")
    static let aiConnection = Notification.Name("app2.ai.connection")
}

/// `window.AppAI`, with Android's message shape `{id, type: result|pending|error, data}` and the
/// `complete`/`error`/`status`/`connection` window events.
@MainActor
final class AIChannel: NSObject, RuntimeChannel, ClosableChannel {
    let name = "AppAI"
    let record: SubappRecord
    unowned let model: AppModel
    weak var presenter: UIViewController?
    weak var session: RuntimeSession?
    private var prompting = false
    private var observers: [NSObjectProtocol] = []
    private var backgroundTasks: [String: UIBackgroundTaskIdentifier] = [:]

    init(record: SubappRecord, model: AppModel, presenter: UIViewController) {
        self.record = record
        self.model = model
        self.presenter = presenter
        super.init()
        observers.append(NotificationCenter.default.addObserver(forName: .aiFinished, object: nil, queue: .main) { [weak self] note in
            guard let id = note.userInfo?["id"] as? String else { return }
            MainActor.assumeIsolated { self?.finished(id) }
        })
        observers.append(NotificationCenter.default.addObserver(forName: .aiConnection, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.connectionChanged() }
        })
    }

    private var engine: AIEngine { model.ai }

    private func respond(_ reply: (String) -> Void, _ id: String, _ type: String, _ data: Any) {
        reply(JSON.string(["id": id, "type": type, "data": data]) ?? "")
    }

    private func fail(_ reply: (String) -> Void, _ id: String, _ code: String, _ message: String) {
        respond(reply, id, "error", ["code": code, "message": message])
    }

    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        self.session = session
        guard message.utf8.count <= 1_000_000, let request = JSON.object(message), let id = request["id"] as? String,
              let action = request["action"] as? String else { return }
        let data = request["data"] as? [String: Any] ?? [:]
        func text(_ key: String) -> String? { data[key] as? String }
        switch action {
        case "providers":
            respond(reply, id, "result", ["providers": [engine.exposed()]])
        case "models":
            let providerId = request["providerId"] as? String ?? "chatgpt"
            Task {
                do {
                    let models = try await engine.models(providerId)
                    respond(reply, id, "result", ["models": models.map { ["id": $0.id, "name": $0.name, "reasoningLevels": $0.reasoningLevels] }])
                } catch let failure as AIFailure {
                    fail(reply, id, failure.code, failure.message)
                } catch {
                    fail(reply, id, "models", "Could not load models.")
                }
            }
        case "capabilities":
            var features: [String: Any] = ["sessions": 1, "idle": "visible", "maxOutputUnits": AIEngine.maxOutputUnits]
            #if CHIMERA_STANDALONE
            features["settings"] = ["ai"]
            #endif
            respond(reply, id, "result", features)
        #if CHIMERA_STANDALONE
        case "openSettings":
            guard UIApplication.shared.applicationState == .active, presenter?.view.window != nil else {
                fail(reply, id, "not_visible", "Open the app to change settings."); return
            }
            model.showSettings = true
            respond(reply, id, "result", true)
        #endif
        case "start", "beginSession":
            for key in ["title", "body", "sessionId"] where data[key] != nil && !(data[key] is String) && !(data[key] is NSNull) {
                fail(reply, id, "invalid_request", "Invalid request."); return
            }
            let providerId = text("providerId") ?? "chatgpt", modelId = text("model") ?? ""
            let begin = { [self] in
                do {
                    if action == "beginSession" {
                        guard UIApplication.shared.applicationState == .active else {
                            throw AIFailure("background_service", "Background work can only be started while the app is on screen.")
                        }
                        respond(reply, id, "result", ["sessionId": try engine.beginSession(appId: record.id, providerId: providerId, model: modelId)])
                    } else {
                        let requestId = try engine.start(appId: record.id, providerId: providerId, model: modelId,
                                                         instructions: text("instructions") ?? "", input: text("input") ?? "",
                                                         effort: text("reasoningEffort"), sessionId: text("sessionId"))
                        holdBackground(requestId, title: text("title"))
                        respond(reply, id, "result", requestId)
                        session.broadcast(JSON.string(["event": "status", "id": requestId, "data": ["status": "running"]]) ?? "")
                    }
                } catch let failure as AIFailure {
                    fail(reply, id, failure.code, failure.message)
                } catch {
                    fail(reply, id, "service", "Could not start the request.")
                }
            }
            if model.grants.isGranted(record.id, .ai) { begin() } else {
                ask { [self] allowed in
                    if allowed { model.grants.set(record.id, .ai, true); begin() } else {
                        fail(reply, id, "permission", "AI was not allowed for this app. Check your AI permissions in settings.")
                    }
                }
            }
        case "endSession":
            if engine.endSession(appId: record.id, sessionId: text("sessionId") ?? "") { respond(reply, id, "result", true) }
            else { fail(reply, id, "not_found", "Session not found.") }
        case "result":
            guard let result = engine.result(appId: record.id, id: request["requestId"] as? String ?? "") else {
                fail(reply, id, "not_found", "Request not found."); return
            }
            if !result.done { respond(reply, id, "pending", NSNull()) }
            else if let error = result.error { fail(reply, id, error.code, error.message) }
            else { respond(reply, id, "result", result.text ?? "") }
        case "cancel":
            let requestId = request["requestId"] as? String ?? ""
            if engine.cancel(appId: record.id, id: requestId) { releaseBackground(requestId); respond(reply, id, "result", true) }
            else { fail(reply, id, "not_found", "Request not found.") }
        case "acknowledge":
            do {
                if try engine.acknowledge(appId: record.id, id: request["requestId"] as? String ?? "") { respond(reply, id, "result", true) }
                else { fail(reply, id, "not_found", "Request not found.") }
            } catch let failure as AIFailure { fail(reply, id, failure.code, failure.message) } catch {}
        default:
            fail(reply, id, "invalid_request", "Unsupported AI command.")
        }
    }

    /// One native disclosure at a time; nothing is sent before Allow.
    private func ask(_ completion: @escaping (Bool) -> Void) {
        guard !prompting, let presenter, presenter.view.window != nil else { completion(false); return }
        prompting = true
        let name = SubappMetadata.load(workspace: record.workspace).name
        let provider = ["chatgpt": "ChatGPT", "openrouter": "OpenRouter", "custom": model.aiCredentials.customBaseURL ?? "your custom AI endpoint"][engine.exposure] ?? "all connected AI providers"
        let cost = engine.exposure == "openrouter" ? (model.settings.openRouterAllowPaid ? "Requests can spend OpenRouter credits." : "Only free OpenRouter models are enabled.")
            : engine.exposure == "custom" ? "Requests use your endpoint's own billing." : "Requests consume your plan usage or credits."
        let alert = UIAlertController(title: "Allow AI for \(name)?",
                                      message: "\(name) will send your prompts, selected text, story context and instructions to \(provider), using the account connected in AI settings.\n\n\(cost)\n\nYou can revoke AI access in the app’s permission settings.",
                                      preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Don't allow", style: .cancel) { [weak self] _ in self?.prompting = false; completion(false) })
        alert.addAction(UIAlertAction(title: "Allow", style: .default) { [weak self] _ in self?.prompting = false; completion(true) })
        presenter.present(alert, animated: true)
    }

    /// iOS has no foreground service: a request gets the system's limited background time, and the
    /// page learns the outcome when it runs again.
    private func holdBackground(_ id: String, title: String?) {
        backgroundTasks[id] = UIApplication.shared.beginBackgroundTask(withName: title ?? "AI request") { [weak self] in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.engine.backgroundExpired(appId: self.record.id, id: id)
                self.releaseBackground(id)
            }
        }
    }

    private func releaseBackground(_ id: String) {
        if let task = backgroundTasks.removeValue(forKey: id) { UIApplication.shared.endBackgroundTask(task) }
    }

    private func finished(_ id: String) {
        guard let result = engine.result(appId: record.id, id: id) else { return }
        releaseBackground(id)
        let event: [String: Any] = result.error.map { ["event": "error", "id": id, "data": ["code": $0.code, "message": $0.message]] }
            ?? ["event": "complete", "id": id, "data": result.text ?? ""]
        session?.broadcast(JSON.string(event) ?? "")
    }

    private func connectionChanged() {
        let exposed = engine.exposed()
        session?.broadcast(JSON.string(["event": "connection", "data": ["providerId": exposed["id"] ?? "", "connected": exposed["connected"] ?? false]]) ?? "")
    }

    /// Closing the screen cancels this app's unfinished requests, like swiping its task away.
    func close() {
        engine.cancelApp(record.id)
        for id in Array(backgroundTasks.keys) { releaseBackground(id) }
        observers.forEach(NotificationCenter.default.removeObserver)
        observers = []
    }
}

#if !CHIMERA_STANDALONE
struct AISettingsSection: View {
    @EnvironmentObject var model: AppModel
    @State private var exposure = "openrouter"
    @State private var openRouterKey = ""
    @State private var customURL = ""
    @State private var customKey = ""
    @State private var allowPaid = false
    @State private var limit = 6
    @State private var status: String?
    @State private var verifying = false

    var body: some View {
        Section {
            Picker("Available to subapps", selection: $exposure) {
                Text("OpenRouter").tag("openrouter")
                Text("Custom endpoint").tag("custom")
                Text("Combined").tag("combined")
                Text("ChatGPT").tag("chatgpt")
            }
            .onChange(of: exposure) { _, value in model.settings.aiExposure = value; NotificationCenter.default.post(name: .aiConnection, object: nil) }
            SecureField("OpenRouter API key", text: $openRouterKey).textInputAutocapitalization(.never).autocorrectionDisabled()
            Toggle("Allow paid OpenRouter models", isOn: $allowPaid)
                .onChange(of: allowPaid) { _, value in model.settings.openRouterAllowPaid = value }
            Button(verifying ? "Verifying…" : "Verify and save OpenRouter") { verifyOpenRouter() }.disabled(verifying || openRouterKey.isEmpty)
            TextField("Custom endpoint (https://host/v1)", text: $customURL).textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
            SecureField("Custom endpoint API key", text: $customKey).textInputAutocapitalization(.never).autocorrectionDisabled()
            Button(verifying ? "Verifying…" : "Verify and save custom endpoint") { verifyCustom() }.disabled(verifying || customURL.isEmpty || customKey.isEmpty)
            Stepper(limit == 0 ? "No start limit" : "\(limit) starts per app per minute", value: $limit, in: 0...60)
                .onChange(of: limit) { _, value in model.settings.aiStartLimitPerMinute = value }
            if let status { Text(status).font(.footnote).foregroundStyle(.secondary) }
        } header: { Text("AI") } footer: {
            Text("Keys are stored in this iPhone's Keychain and never in a subapp. ChatGPT sign-in is not available in this build yet.")
        }
        .onAppear {
            exposure = model.settings.aiExposure
            openRouterKey = KeychainCredentials.read("openrouter") ?? ""
            customURL = model.settings.string("customBaseURL") ?? ""
            customKey = KeychainCredentials.read("custom") ?? ""
            allowPaid = model.settings.openRouterAllowPaid
            limit = model.settings.aiStartLimitPerMinute
        }
    }

    private func verifyOpenRouter() {
        verifying = true
        let key = openRouterKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let provider = OpenRouterProvider(credentials: model.aiCredentials)
        Task {
            do {
                try await provider.verify(key: key)
                KeychainCredentials.write("openrouter", key)
                status = "OpenRouter connected."
                NotificationCenter.default.post(name: .aiConnection, object: nil)
            } catch let failure as AIFailure { status = failure.message } catch { status = "Could not reach OpenRouter." }
            verifying = false
        }
    }

    private func verifyCustom() {
        guard let base = CustomEndpointProvider.validBase(customURL) else { status = "Enter an https:// base URL such as https://host/v1."; return }
        verifying = true
        let key = customKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let provider = CustomEndpointProvider(credentials: model.aiCredentials)
        Task {
            do {
                let count = try await provider.verify(base: base.absoluteString, key: key)
                model.settings.setString("customBaseURL", base.absoluteString)
                KeychainCredentials.write("custom", key)
                status = "Custom endpoint connected (\(count) models)."
                NotificationCenter.default.post(name: .aiConnection, object: nil)
            } catch let failure as AIFailure { status = failure.message } catch { status = "Could not reach the endpoint." }
            verifying = false
        }
    }
}
#endif
