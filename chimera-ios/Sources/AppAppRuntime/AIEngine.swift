import AppAppCore
import Foundation

/// Typed AI failure; `code` is the subapp-facing error code (`authentication`, `usage_limit`, ...).
public struct AIFailure: Error, Equatable {
    public let code: String
    public let message: String
    public init(_ code: String, _ message: String) { self.code = code; self.message = message }
}

public struct AIModel: Equatable {
    public let id: String
    public let name: String
    public let reasoningLevels: [String]
}

public protocol AIProvider: AnyObject {
    var id: String { get }
    var name: String { get }
    var connected: Bool { get }
    func models() async throws -> [AIModel]
    func generate(model: String, instructions: String, input: String, effort: String?) async throws -> String
}

/// Credentials and choices the user configures for the app; stored natively (Keychain).
public protocol AICredentials: AnyObject {
    var exposure: String { get }
    var openRouterKey: String? { get }
    var allowPaidOpenRouter: Bool { get }
    var customBaseURL: String? { get }
    var customKey: String? { get }
    /// Providers the user switched off for the app, and the models they limited one to (nil: all).
    var disabledProviders: Set<String> { get }
    func allowedModels(_ providerId: String) -> [String]?
}

public extension AICredentials {
    var disabledProviders: Set<String> { [] }
    func allowedModels(_ providerId: String) -> [String]? { nil }
}

/// One request ledger for every subapp, like Android's `AppAiManager`: requests are bound to the
/// app that started them, run independently, and stay retrievable until acknowledged or cancelled.
@MainActor
public final class AIEngine {
    public struct Request {
        public let appId: String
        let provider: String
        public var done = false
        public var text: String?
        public var error: AIFailure?
        var task: Task<Void, Never>?
        var sessionId: String?
    }

    public static let maxInputUnits = 100_000
    public static let maxOutputUnits = 4_194_304
    public let providers: [AIProvider]
    public let credentials: AICredentials
    public private(set) var requests: [String: Request] = [:]
    private var sessions: [String: (appId: String, ended: String?)] = [:]
    /// Called when a request finishes, so pages and notifications can update.
    public var onFinished: ((String, Request) -> Void)?
    public var onStarted: ((String, Request) -> Void)?

    public init(credentials: AICredentials, providers: [AIProvider]) {
        self.credentials = credentials
        self.providers = providers
    }

    public var exposure: String { credentials.exposure }

    /// Connected providers the user left switched on.
    var enabled: [AIProvider] { providers.filter { $0.connected && !credentials.disabledProviders.contains($0.id) } }

    private func allowed(_ providerId: String, _ models: [AIModel]) -> [AIModel] {
        guard let chosen = credentials.allowedModels(providerId) else { return models }
        return models.filter { chosen.contains($0.id) }
    }

    public func exposed() -> [String: Any] {
        if exposure == "combined" { return ["id": "combined", "name": "App² AI", "connected": !enabled.isEmpty] }
        guard let provider = providers.first(where: { $0.id == exposure }) else { return ["id": exposure, "name": exposure, "connected": false] }
        return ["id": provider.id, "name": provider.name, "connected": provider.connected]
    }

    private func requireExposed(_ id: String) throws {
        guard id == exposure else { throw AIFailure("provider", "This provider is not available to subapps. Review this app’s settings.") }
    }

    static func combinedId(_ provider: String, _ model: String) -> String {
        "v1:\(provider):" + Data(model.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    public func models(_ providerId: String) async throws -> [AIModel] {
        try requireExposed(providerId)
        if providerId != "combined" {
            guard let provider = providers.first(where: { $0.id == providerId }) else { throw AIFailure("provider", "Unsupported provider.") }
            guard provider.connected else { throw AIFailure("authentication", "Connect \(provider.name) in this app’s settings.") }
            return allowed(providerId, try await Self.modelList(provider))
        }
        let connected = enabled
        guard !connected.isEmpty else { throw AIFailure("authentication", "Connect an AI provider in this app’s settings.") }
        var all: [AIModel] = []
        for provider in connected {
            all += allowed(provider.id, try await Self.modelList(provider)).map {
                AIModel(id: Self.combinedId(provider.id, $0.id), name: "\(provider.name) · \($0.name)", reasoningLevels: $0.reasoningLevels)
            }
        }
        return all
    }

    /// A provider's model list, with a lost connection reported as such, like a request's: pages wait on `network`
    /// and `timeout` instead of treating the service as broken.
    static func modelList(_ provider: AIProvider) async throws -> [AIModel] {
        do { return try await provider.models() }
        catch let error as URLError { throw connectionFailure(error) }
    }

    private static func connectionFailure(_ error: URLError) -> AIFailure {
        error.code == .timedOut ? AIFailure("timeout", "The AI service did not answer in time.")
            : AIFailure("network", "The connection to the AI service failed.")
    }

    func route(_ providerId: String, _ model: String) throws -> (AIProvider, String) {
        try requireExposed(providerId)
        let invalid = AIFailure("invalid_request", "Choose a model from the current model list.")
        var provider: AIProvider?
        var routed = model
        if providerId == "combined" {
            let parts = model.split(separator: ":", maxSplits: 2).map(String.init)
            guard parts.count == 3, parts[0] == "v1", let p = providers.first(where: { $0.id == parts[1] }),
                  !credentials.disabledProviders.contains(p.id) else { throw invalid }
            var base64 = parts[2].replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            while base64.count % 4 != 0 { base64 += "=" }
            guard let data = Data(base64Encoded: base64), let decoded = String(data: data, encoding: .utf8), !decoded.isEmpty,
                  Self.combinedId(p.id, decoded) == model else { throw invalid }
            provider = p
            routed = decoded
        } else {
            provider = providers.first { $0.id == providerId }
        }
        guard let provider else { throw AIFailure("provider", "Unsupported provider.") }
        guard !credentials.disabledProviders.contains(provider.id) else { throw invalid }
        guard provider.connected else { throw AIFailure("authentication", "Connect \(provider.name) in this app’s settings.") }
        guard credentials.allowedModels(provider.id)?.contains(routed) != false else { throw invalid }
        return (provider, routed)
    }

    public func beginSession(appId: String, providerId: String, model: String) throws -> String {
        _ = try route(providerId, model)
        let id = "session-\(UUID().uuidString.lowercased())"
        sessions[id] = (appId, nil)
        return id
    }

    public func endSession(appId: String, sessionId: String) -> Bool {
        guard let session = sessions[sessionId], session.appId == appId else { return false }
        sessions[sessionId] = (appId, session.ended ?? "session_ended")
        return true
    }

    /// Validates, routes and starts one request; returns its ID immediately.
    public func start(appId: String, providerId: String, model: String, instructions: String, input: String,
                      effort: String?, sessionId: String?) throws -> String {
        guard !model.isEmpty, model.utf16.count <= 8192, providerId.utf16.count <= 32,
              input.utf16.count <= Self.maxInputUnits, instructions.utf16.count <= Self.maxInputUnits else {
            throw AIFailure("invalid_request", "Invalid request.")
        }
        if let sessionId {
            guard let session = sessions[sessionId], session.appId == appId else { throw AIFailure("not_found", "Session not found.") }
            if let ended = session.ended { throw AIFailure(ended == "session_ended" ? "session_ended" : ended, "This operation session has ended.") }
        }
        let (provider, routed) = try route(providerId, model)
        let id = "req-\(UUID().uuidString.lowercased())"
        var request = Request(appId: appId, provider: provider.id)
        request.sessionId = sessionId
        request.task = Task { [weak self] in
            let outcome: Result<String, AIFailure>
            do {
                let text = try await provider.generate(model: routed, instructions: instructions, input: input, effort: effort)
                outcome = text.utf16.count >= Self.maxOutputUnits
                    ? .failure(AIFailure("response_too_large", "The answer is longer than this device accepts."))
                    : .success(text)
            } catch let failure as AIFailure {
                outcome = .failure(failure)
            } catch is CancellationError {
                return
            } catch let error as URLError {
                outcome = .failure(Self.connectionFailure(error))
            } catch {
                outcome = .failure(AIFailure("service", "The AI service could not complete the request."))
            }
            self?.finish(id, outcome)
        }
        requests[id] = request
        onStarted?(id, request)
        return id
    }

    private func finish(_ id: String, _ outcome: Result<String, AIFailure>) {
        guard var request = requests[id], !request.done else { return }
        request.done = true
        request.task = nil
        switch outcome {
        case .success(let text): request.text = text
        case .failure(let failure): request.error = failure
        }
        requests[id] = request
        onFinished?(id, request)
    }

    public func result(appId: String, id: String) -> Request? {
        guard let request = requests[id], request.appId == appId else { return nil }
        return request
    }

    /// Retain the terminal result so a suspended page can recover when it becomes active.
    public func backgroundExpired(appId: String, id: String) {
        guard let request = requests[id], request.appId == appId, !request.done else { return }
        request.task?.cancel()
        finish(id, .failure(AIFailure("timeout", "Background time expired. Reopen the app and retry.")))
    }

    public func cancel(appId: String, id: String) -> Bool {
        guard let request = requests[id], request.appId == appId else { return false }
        request.task?.cancel()
        requests[id] = nil
        return true
    }

    public func acknowledge(appId: String, id: String) throws -> Bool {
        guard let request = requests[id], request.appId == appId else { return false }
        guard request.done else { throw AIFailure("invalid_request", "Only completed requests can be acknowledged.") }
        requests[id] = nil
        return true
    }

    /// The user turned this service off or removed it: the page learns why its requests ended.
    func cancelProvider(_ provider: String) {
        for (id, request) in requests where request.provider == provider && !request.done {
            request.task?.cancel()
            finish(id, .failure(AIFailure("authentication", "This AI service was turned off or removed.")))
        }
    }

    /// Deleting or closing an app cancels its unfinished requests.
    public func cancelApp(_ appId: String) {
        for (id, request) in requests where request.appId == appId {
            request.task?.cancel()
            requests[id] = nil
        }
    }
}

/// OpenRouter Chat Completions (non-streaming), free models only unless paid models are enabled.
public final class OpenRouterProvider: AIProvider {
    public let id = "openrouter"
    public let name = "OpenRouter"
    let credentials: AICredentials
    let session: URLSession
    static let base = URL(string: "https://openrouter.ai/api/v1")!

    public init(credentials: AICredentials, session: URLSession = .shared) {
        self.credentials = credentials
        self.session = session
    }

    public var connected: Bool { !(credentials.openRouterKey ?? "").isEmpty }

    func request(_ path: String, key: String) -> URLRequest {
        var request = URLRequest(url: Self.base.appendingPathComponent(path))
        request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        request.setValue("AppApp", forHTTPHeaderField: "X-OpenRouter-Title")
        request.timeoutInterval = 600
        return request
    }

    func key() throws -> String {
        guard let key = credentials.openRouterKey, !key.isEmpty else {
            throw AIFailure("authentication", "Add an OpenRouter API key in this app’s settings.")
        }
        return key
    }

    public func verify(key: String) async throws {
        let (data, response) = try await session.data(for: request("key", key: key))
        try Self.check(response, data)
        guard (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["data"] is [String: Any] else {
            throw AIFailure("invalid_response", "OpenRouter sent an unexpected answer.")
        }
    }

    public func models() async throws -> [AIModel] {
        let (data, response) = try await session.data(for: request("models", key: try key()))
        try Self.check(response, data)
        guard let rows = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["data"] as? [[String: Any]] else {
            throw AIFailure("invalid_response", "OpenRouter sent an unexpected model list.")
        }
        let allowPaid = credentials.allowPaidOpenRouter
        var seen = Set<String>()
        return rows.compactMap { row -> AIModel? in
            guard let id = row["id"] as? String, !id.isEmpty, seen.insert(id).inserted,
                  let architecture = row["architecture"] as? [String: Any],
                  (architecture["input_modalities"] as? [String])?.contains("text") == true,
                  (architecture["output_modalities"] as? [String])?.contains("text") == true else { return nil }
            if !allowPaid && !Self.isFree(row["pricing"] as? [String: Any]) { return nil }
            return AIModel(id: id, name: (row["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? id, reasoningLevels: [])
        }
    }

    /// Prompt and completion prices are required and every advertised price must be zero.
    static func isFree(_ pricing: [String: Any]?) -> Bool {
        guard let pricing, pricing["prompt"] != nil, pricing["completion"] != nil else { return false }
        return pricing.values.allSatisfy { value in
            let text = (value as? String) ?? (value as? NSNumber)?.stringValue ?? ""
            return Decimal(string: text).map { $0 == 0 } ?? false
        }
    }

    public func generate(model: String, instructions: String, input: String, effort: String?) async throws -> String {
        if effort != nil { throw AIFailure("invalid_request", "OpenRouter reasoning options are not supported in this version.") }
        guard try await models().contains(where: { $0.id == model }) else {
            throw AIFailure("invalid_request", "This OpenRouter model is unavailable or excluded by your free-model setting.")
        }
        var messages: [[String: String]] = []
        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { messages.append(["role": "system", "content": instructions]) }
        messages.append(["role": "user", "content": input])
        var body: [String: Any] = ["model": model, "stream": false, "messages": messages]
        if !credentials.allowPaidOpenRouter { body["provider"] = ["max_price": ["prompt": 0, "completion": 0, "request": 0]] }
        var request = request("chat/completions", key: try key())
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data)
        return try ChatCompletions.text(data, service: "OpenRouter")
    }

    static func check(_ response: URLResponse, _ data: Data) throws {
        guard let status = (response as? HTTPURLResponse)?.statusCode else { throw AIFailure("network", "No response from OpenRouter.") }
        switch status {
        case 200..<300: return
        case _ where AIRefusal.matches(data): throw AIRefusal.failure("OpenRouter")
        case 401: throw AIFailure("authentication", "OpenRouter key is invalid or expired. Replace it in this app’s settings.")
        case 402: throw AIFailure("usage_limit", "OpenRouter credits are insufficient. Choose a free model or review your OpenRouter account.")
        case 403: throw AIFailure("permission", "OpenRouter does not permit this request. Review your account and model access.")
        case 429: throw AIFailure("usage_limit", "OpenRouter quota or rate limit reached. Try again later or review your account limits.")
        case 400, 404, 422: throw AIFailure("invalid_request", "OpenRouter could not accept this model or request. Refresh models and check your selection.")
        default: throw AIFailure("service", "OpenRouter could not complete the request. Try again later.")
        }
    }
}

/// Any OpenAI-compatible HTTPS endpoint (`/models`, `/chat/completions`).
public final class CustomEndpointProvider: AIProvider {
    public let id = "custom"
    public let name = "Custom endpoint"
    let credentials: AICredentials
    let session: URLSession

    public init(credentials: AICredentials, session: URLSession = .shared) {
        self.credentials = credentials
        self.session = session
    }

    public var connected: Bool { credentials.customBaseURL != nil && !(credentials.customKey ?? "").isEmpty }

    public static func validBase(_ text: String) -> URL? {
        guard var components = URLComponents(string: text.trimmingCharacters(in: .whitespacesAndNewlines)),
              components.scheme?.lowercased() == "https", let host = components.host, !host.isEmpty,
              components.user == nil, components.password == nil, components.query == nil, components.fragment == nil else { return nil }
        while components.path.hasSuffix("/") { components.path.removeLast() }
        return components.url
    }

    func request(_ path: String, base: String? = nil, key: String? = nil) throws -> URLRequest {
        guard let url = Self.validBase(base ?? credentials.customBaseURL ?? ""), let key = key ?? credentials.customKey, !key.isEmpty else {
            throw AIFailure("authentication", "Set up the custom endpoint in this app’s settings.")
        }
        var request = URLRequest(url: url.appendingPathComponent(path))
        request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        request.timeoutInterval = 600
        return request
    }

    public func verify(base: String, key: String) async throws -> Int {
        let (data, response) = try await session.data(for: try request("models", base: base, key: key))
        try Self.check(response, data)
        return try Self.parseModels(data).count
    }

    static func parseModels(_ data: Data) throws -> [AIModel] {
        guard let rows = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["data"] as? [[String: Any]] else {
            throw AIFailure("invalid_response", "The custom endpoint sent an unexpected model list.")
        }
        return rows.compactMap { row in (row["id"] as? String).map { AIModel(id: $0, name: $0, reasoningLevels: []) } }
    }

    public func models() async throws -> [AIModel] {
        let (data, response) = try await session.data(for: try request("models"))
        try Self.check(response, data)
        return try Self.parseModels(data)
    }

    public func generate(model: String, instructions: String, input: String, effort: String?) async throws -> String {
        if effort != nil { throw AIFailure("invalid_request", "The custom endpoint has no reasoning levels.") }
        var messages: [[String: String]] = []
        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { messages.append(["role": "system", "content": instructions]) }
        messages.append(["role": "user", "content": input])
        var request = try request("chat/completions")
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: ["model": model, "stream": false, "messages": messages])
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data)
        return try ChatCompletions.text(data, service: "The custom endpoint")
    }

    static func check(_ response: URLResponse, _ data: Data) throws {
        guard let status = (response as? HTTPURLResponse)?.statusCode else { throw AIFailure("network", "No response from the custom endpoint.") }
        switch status {
        case 200..<300: return
        case _ where AIRefusal.matches(data): throw AIRefusal.failure("The custom endpoint")
        case 401, 403: throw AIFailure("authentication", "The custom endpoint refused the API key. Review it in this app’s settings.")
        case 429: throw AIFailure("usage_limit", "The custom endpoint's quota or rate limit was reached.")
        case 400, 404, 422: throw AIFailure("invalid_request", "The custom endpoint could not accept this model or request.")
        default: throw AIFailure("service", "The custom endpoint could not complete the request.")
        }
    }
}

enum AIRefusal {
    static func failure(_ service: String) -> AIFailure { AIFailure("refused", "\(service) declined this request.") }

    /// A policy refusal sent as an HTTP error, as Android reads it: a `…_policy` code, or
    /// OpenRouter's moderation error naming the flagged input.
    static func matches(_ data: Data) -> Bool {
        let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        guard let error = object?["error"] else { return false }
        let fields = error as? [String: Any]
        let code = (error as? String) ?? (fields?["code"] as? String) ?? ""
        return code.hasSuffix("_policy") || code.hasSuffix("policy_violation")
            || (fields?["metadata"] as? [String: Any])?["flagged_input"] != nil
    }
}

enum ChatCompletions {
    /// Completed text only: a truncated, refused or malformed answer is a typed failure.
    static func text(_ data: Data, service: String) throws -> String {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw AIFailure("invalid_response", "\(service) sent something that is not a valid answer.")
        }
        if object["error"] != nil { throw AIFailure("service", "\(service) could not complete the request.") }
        guard let choices = object["choices"] as? [[String: Any]], choices.count == 1 else {
            throw AIFailure("invalid_response", "\(service) sent something that is not a valid answer.")
        }
        let finish = choices[0]["finish_reason"] as? String
        if finish == "length" { throw AIFailure("incomplete", "The answer was cut off at the model's output limit.") }
        if finish == "content_filter" { throw AIRefusal.failure(service) }
        guard finish == "stop" else { throw AIFailure("invalid_response", "\(service) did not return a complete, unblocked response.") }
        let message = choices[0]["message"] as? [String: Any]
        if let refusal = message?["refusal"] as? String, !refusal.isEmpty { throw AIRefusal.failure(service) }
        guard let content = message?["content"] as? String, !content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw AIFailure("invalid_response", "\(service) sent an answer without text.")
        }
        return content
    }
}
