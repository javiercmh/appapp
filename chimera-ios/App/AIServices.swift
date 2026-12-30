import AppAppCore
import AppAppRuntime
import SafariServices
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
    var disabledProviders: Set<String> { settings.disabledAIProviders }
    func allowedModels(_ providerId: String) -> [String]? { settings.allowedAIModels(providerId) }
    var openRouterKey: String? { Self.read("openrouter") }
    var geminiKey: String? { Self.read("gemini") }
    var claudeKey: String? { Self.read("claude") }
    var chatGPTAccount: ChatGPTAccount? {
        guard let raw = Self.read("chatgpt") else { return nil }
        return try? JSONDecoder().decode(ChatGPTAccount.self, from: Data(raw.utf8))
    }

    @discardableResult func saveChatGPTAccount(_ account: ChatGPTAccount?) -> Bool {
        guard let account else { return Self.write("chatgpt", nil) }
        guard let data = try? JSONEncoder().encode(account) else { return false }
        return Self.write("chatgpt", String(decoding: data, as: UTF8.self))
    }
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
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecSuccess, let data = result as? Data {
            return String(data: data, encoding: .utf8)
        }
        #if targetEnvironment(simulator)
        if status == errSecMissingEntitlement {
            return simulatorFallbackRead(account)
        }
        #endif
        return nil
    }

    @discardableResult static func write(_ account: String, _ value: String?) -> Bool {
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                    kSecAttrAccount as String: account]
        guard let value, !value.isEmpty else {
            let status = SecItemDelete(query as CFDictionary)
            #if targetEnvironment(simulator)
            if status == errSecMissingEntitlement { return simulatorFallbackWrite(account, nil) }
            #endif
            return status == errSecSuccess || status == errSecItemNotFound
        }
        let attributes: [String: Any] = [kSecValueData as String: Data(value.utf8),
                                         kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        #if targetEnvironment(simulator)
        if status == errSecMissingEntitlement { return simulatorFallbackWrite(account, value) }
        #endif
        guard status == errSecItemNotFound else { return status == errSecSuccess }
        let addStatus = SecItemAdd(query.merging(attributes) { _, new in new } as CFDictionary, nil)
        #if targetEnvironment(simulator)
        if addStatus == errSecMissingEntitlement { return simulatorFallbackWrite(account, value) }
        #endif
        return addStatus == errSecSuccess
    }

    #if targetEnvironment(simulator)
    /// Unsigned simulator builds lack Keychain entitlements (`errSecMissingEntitlement`); never compiled for physical devices.
    private static var simulatorFallbackURL: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Chimera", isDirectory: true)
            .appendingPathComponent(".sim-keychain.json")
    }

    private static func simulatorFallbackRead(_ account: String) -> String? {
        guard let data = try? Data(contentsOf: simulatorFallbackURL),
              let dict = try? JSONDecoder().decode([String: String].self, from: data) else { return nil }
        return dict[account]
    }

    private static func simulatorFallbackWrite(_ account: String, _ value: String?) -> Bool {
        let url = simulatorFallbackURL
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        var dict = (try? Data(contentsOf: url)).flatMap { try? JSONDecoder().decode([String: String].self, from: $0) } ?? [:]
        dict[account] = value
        guard let data = try? JSONEncoder().encode(dict) else { return false }
        return (try? data.write(to: url, options: .atomic)) != nil
    }
    #endif
}

extension KeychainCredentials: ChatGPTAccountStore {}

#if CHIMERA_STANDALONE
extension KeychainCredentials: AIServiceStore {
    func saveKey(_ key: String, url: String?, provider: String) -> Bool {
        if provider == "custom" {
            guard let url, let value = try? JSONEncoder().encode(["url": url, "key": key]) else { return false }
            return Self.write("customConnection", String(decoding: value, as: UTF8.self))
        }
        guard ["openrouter", "gemini", "claude"].contains(provider) else { return false }
        return Self.write(provider, key)
    }

    func removeKey(_ provider: String) -> Bool {
        if provider == "custom" { return Self.write("customConnection", nil) }
        guard ["chatgpt", "openrouter", "gemini", "claude"].contains(provider) else { return false }
        return Self.write(provider, nil)
    }
    func setAllowPaid(_ allow: Bool) { settings.openRouterAllowPaid = allow }
    func setExposure(_ exposure: String) { settings.aiExposure = exposure }
    func setDisabledProviders(_ providers: Set<String>) { settings.disabledAIProviders = providers }
    func setAllowedModels(_ models: [String]?, provider: String) { settings.setAllowedAIModels(provider, models) }
}
#endif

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
    private var observers: [NSObjectProtocol] = []
    private var backgroundTasks: [String: UIBackgroundTaskIdentifier] = [:]
    #if CHIMERA_STANDALONE
    private var chatGPTSignInTask: Task<Void, Never>?
    private weak var chatGPTSafari: SFSafariViewController?
    #endif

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
        guard message.utf8.count <= 20_000_000, let request = JSON.object(message), let id = request["id"] as? String,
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
                    respond(reply, id, "result", ["models": models.map { $0.json() }])
                } catch let failure as AIFailure {
                    fail(reply, id, failure.code, failure.message)
                } catch {
                    fail(reply, id, "models", "Could not load models.")
                }
            }
        case "capabilities":
            var features: [String: Any] = ["sessions": 1, "idle": "visible", "maxOutputUnits": AIEngine.maxOutputUnits,
                                           "images": AIImage.capabilities]
            #if CHIMERA_STANDALONE
            features["services"] = 2
            #endif
            respond(reply, id, "result", features)
        #if CHIMERA_STANDALONE
        case "servicesList", "servicesConnect", "servicesSetEnabled", "servicesSetModels", "servicesAllowPaid",
             "servicesDisconnect", "servicesModels", "servicesSaveKey":
            services(action, id: id, data: data, reply: reply)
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
                        let images = try AIImage.parse(data["images"])
                        let requestId = try engine.start(appId: record.id, providerId: providerId, model: modelId,
                                                         instructions: text("instructions") ?? "", input: text("input") ?? "",
                                                         effort: text("reasoningEffort"), sessionId: text("sessionId"), images: images)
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
            begin()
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

    #if CHIMERA_STANDALONE
    private func services(_ action: String, id: String, data: [String: Any], reply: @escaping (String) -> Void) {
        let list = model.services
        let providerId = data["providerId"] as? String ?? ""
        let done = { self.respond(reply, id, "result", true) }
        Task {
            do {
                switch action {
                case "servicesList":
                    respond(reply, id, "result", list.list())
                case "servicesConnect":
                    try connect(try list.resolve(providerId))
                    done()
                case "servicesSaveKey":
                    let saved = try await list.saveKey(providerId, key: data["key"] as? String ?? "", url: data["url"] as? String)
                    respond(reply, id, "result", ["providerId": saved])
                case "servicesSetEnabled":
                    guard let enabled = data["enabled"] as? Bool else { throw AIFailure("invalid_request", "Invalid request.") }
                    try list.setEnabled(providerId, enabled)
                    done()
                case "servicesSetModels":
                    let models = data["models"] as? [String]
                    guard models != nil || data["models"] is NSNull, (models?.count ?? 0) <= 2000 else {
                        throw AIFailure("invalid_request", "Invalid request.")
                    }
                    try list.setModels(providerId, models)
                    done()
                case "servicesAllowPaid":
                    guard let allow = data["allow"] as? Bool else { throw AIFailure("invalid_request", "Invalid request.") }
                    try list.setAllowPaid(allow)
                    done()
                case "servicesDisconnect":
                    if providerId == "chatgpt", let chatGPT = model.chatGPT {
                        await chatGPT.signOut()
                    }
                    try list.disconnect(providerId)
                    done()
                default:
                    let models = try await list.models(providerId)
                    respond(reply, id, "result", ["models": models.map { $0.json() }])
                }
            } catch let failure as AIFailure {
                fail(reply, id, failure.code, failure.message)
            } catch {
                fail(reply, id, "service", "Could not update AI services.")
            }
        }
    }

    /// The key is typed in a native field, so it never passes through the page.
    private func connect(_ provider: String, problem: String? = nil) throws {
        guard UIApplication.shared.applicationState == .active, let presenter, presenter.view.window != nil else {
            throw AIFailure("not_visible", "Open the app to change settings.")
        }
        guard presenter.presentedViewController == nil else { throw AIFailure("busy", "Another window is open.") }
        if provider == "chatgpt" {
            try connectChatGPT(presenter: presenter)
            return
        }
        let custom = provider == "custom"
        let titles = ["openrouter": "OpenRouter", "gemini": "Gemini", "claude": "Claude", "custom": "Custom endpoint"]
        let alert = UIAlertController(title: titles[provider] ?? provider,
                                      message: problem ?? "The key is stored in this device’s Keychain.", preferredStyle: .alert)
        if custom {
            alert.addTextField { [model] field in
                field.placeholder = "https://host/v1"
                field.text = model.aiCredentials.customBaseURL
                field.keyboardType = .URL
                field.autocapitalizationType = .none
                field.autocorrectionType = .no
            }
        }
        alert.addTextField { field in
            field.placeholder = "API key"
            field.isSecureTextEntry = true
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        alert.addAction(UIAlertAction(title: "Verify and connect", style: .default) { [weak self, weak alert] _ in
            let fields = alert?.textFields ?? []
            let url = custom ? fields.first?.text : nil, key = fields.last?.text ?? ""
            Task { @MainActor in
                guard let self else { return }
                do { _ = try await self.model.services.saveKey(provider, key: key, url: url) }
                catch { try? self.connect(provider, problem: (error as? AIFailure)?.message ?? "Couldn’t verify this connection.") }
            }
        })
        alert.overrideUserInterfaceStyle = model.dialogStyle
        presenter.present(alert, animated: true)
    }

    private func connectChatGPT(presenter: UIViewController) throws {
        guard let chatGPT = model.chatGPT else { throw AIFailure("unknown_provider", "Unknown AI provider.") }
        chatGPTSignInTask?.cancel()
        let server = try ChatGPTLoopbackServer(appName: model.name)
        let hostId = chatGPT.account?.hostId ?? "urn:uuid:\(UUID().uuidString.lowercased())"
        let attempt = ChatGPTOAuthAttempt(redirectURI: server.redirectURI, hostId: hostId,
                                          existing: chatGPT.account, agentName: model.name)
        let safari = SFSafariViewController(url: attempt.authorizationURL())
        safari.delegate = self
        safari.dismissButtonStyle = .cancel
        safari.overrideUserInterfaceStyle = model.dialogStyle
        chatGPTSafari = safari
        model.services.chatGPTConnecting = true
        model.connectionChanged()
        presenter.present(safari, animated: true)

        chatGPTSignInTask = Task { @MainActor [weak self, weak safari] in
            defer {
                self?.model.services.chatGPTConnecting = false
                self?.chatGPTSignInTask = nil
                self?.model.connectionChanged()
            }
            do {
                let result = try await server.awaitCallback(attempt: attempt)
                safari?.dismiss(animated: true)
                switch result {
                case .denied:
                    return
                case .success(let code, let clientId):
                    _ = try await chatGPT.exchange(attempt: attempt, code: code, clientId: clientId)
                    self?.model.services.chatGPTConnected()
                }
            } catch {
                safari?.dismiss(animated: true)
            }
        }
    }
    #endif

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
        #if CHIMERA_STANDALONE
        chatGPTSignInTask?.cancel()
        chatGPTSignInTask = nil
        #endif
        engine.cancelApp(record.id)
        for id in Array(backgroundTasks.keys) { releaseBackground(id) }
        observers.forEach(NotificationCenter.default.removeObserver)
        observers = []
    }
}

#if CHIMERA_STANDALONE
extension AIChannel: SFSafariViewControllerDelegate {
    nonisolated func safariViewControllerDidFinish(_ controller: SFSafariViewController) {
        Task { @MainActor [weak self] in
            self?.chatGPTSignInTask?.cancel()
            self?.chatGPTSignInTask = nil
        }
    }
}
#endif

#if !CHIMERA_STANDALONE
struct AISettingsSection: View {
    @EnvironmentObject var model: AppModel
    @State private var exposure = "openrouter"
    @State private var openRouterKey = ""
    @State private var customURL = ""
    @State private var customKey = ""
    @State private var allowPaid = false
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
