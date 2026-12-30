import AppAppCore
import Foundation

/// Typed AI failure; `code` is the subapp-facing error code (`authentication`, `usage_limit`, ...).
public struct AIFailure: Error, Equatable {
    public let code: String
    public let message: String
    public init(_ code: String, _ message: String) { self.code = code; self.message = message }
}

public struct AIImage: Equatable, Sendable {
    public let mimeType: String
    public let base64: String
    public var dataURL: String { "data:\(mimeType);base64,\(base64)" }

    public static let maxCount = 4
    public static let maxBytes = 5 * 1024 * 1024
    public static let maxTotalBytes = 10 * 1024 * 1024
    public static let types = ["image/jpeg", "image/png", "image/webp"]
    public static var capabilities: [String: Any] {
        ["max": maxCount, "maxBytes": maxBytes, "maxTotalBytes": maxTotalBytes, "types": types]
    }

    public init(mimeType: String, base64: String) {
        self.mimeType = mimeType
        self.base64 = base64
    }

    public static func parse(_ raw: Any?) throws -> [AIImage] {
        guard let raw, !(raw is NSNull) else { return [] }
        guard let items = raw as? [Any] else { throw AIFailure("invalid_request", "images must be an array.") }
        guard items.count <= maxCount else { throw AIFailure("invalid_request", "At most \(maxCount) images can be sent.") }
        var total = 0
        return try items.map { item in
            guard let obj = item as? [String: Any],
                  let mime = obj["mimeType"] as? String,
                  let data = obj["data"] as? String else {
                throw AIFailure("invalid_request", "Each image needs mimeType and data.")
            }
            guard types.contains(mime) else {
                throw AIFailure("invalid_request", "Unsupported image type. Use image/jpeg, image/png or image/webp.")
            }
            let base64 = data.filter { !$0.isWhitespace }
            if base64.utf8.count / 4 * 3 > maxBytes + 3 {
                throw AIFailure("invalid_request", "An image is larger than \(maxBytes / 1024 / 1024) MiB.")
            }
            guard let bytes = Data(base64Encoded: base64) else {
                throw AIFailure("invalid_request", "Image data is not valid base64.")
            }
            guard !bytes.isEmpty else { throw AIFailure("invalid_request", "An image is empty.") }
            guard bytes.count <= maxBytes else {
                throw AIFailure("invalid_request", "An image is larger than \(maxBytes / 1024 / 1024) MiB.")
            }
            total += bytes.count
            guard total <= maxTotalBytes else {
                throw AIFailure("invalid_request", "The images together are larger than \(maxTotalBytes / 1024 / 1024) MiB.")
            }
            guard matches(mime, bytes) else {
                throw AIFailure("invalid_request", "Image data does not match its declared type.")
            }
            return AIImage(mimeType: mime, base64: base64)
        }
    }

    private static func matches(_ mime: String, _ b: Data) -> Bool {
        switch mime {
        case "image/jpeg": return b.count >= 3 && b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF
        case "image/png": return b.count >= 4 && b[0] == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
        case "image/webp": return b.count >= 12 && b[0..<4] == Data("RIFF".utf8) && b[8..<12] == Data("WEBP".utf8)
        default: return false
        }
    }
}

public struct AIModel: Equatable {
    public let id: String
    public let name: String
    public let reasoningLevels: [String]
    public let group: String?
    public let label: String?
    public let images: Bool?

    public init(id: String, name: String, reasoningLevels: [String], group: String? = nil, label: String? = nil, images: Bool? = nil) {
        self.id = id
        self.name = name
        self.reasoningLevels = reasoningLevels
        self.group = group
        self.label = label
        self.images = images
    }

    public func json() -> [String: Any] {
        var result: [String: Any] = ["id": id, "name": name, "reasoningLevels": reasoningLevels]
        if let group { result["group"] = group }
        if let label { result["label"] = label }
        if let images { result["images"] = images }
        return result
    }
}

public protocol AIProvider: AnyObject {
    var id: String { get }
    var name: String { get }
    var connected: Bool { get }
    func models() async throws -> [AIModel]
    func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage]) async throws -> String
}

public extension AIProvider {
    func generate(model: String, instructions: String, input: String, effort: String?) async throws -> String {
        try await generate(model: model, instructions: instructions, input: input, effort: effort, images: [])
    }
}

/// Credentials and choices the user configures for the app; stored natively (Keychain).
public protocol AICredentials: AnyObject {
    var exposure: String { get }
    var openRouterKey: String? { get }
    var allowPaidOpenRouter: Bool { get }
    var geminiKey: String? { get }
    var claudeKey: String? { get }
    var customBaseURL: String? { get }
    var customKey: String? { get }
    /// Providers the user switched off for the app, and the models they limited one to (nil: all).
    var disabledProviders: Set<String> { get }
    func allowedModels(_ providerId: String) -> [String]?
}

public extension AICredentials {
    var geminiKey: String? { nil }
    var claudeKey: String? { nil }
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

    public nonisolated static let maxInputUnits = 100_000
    public nonisolated static let maxOutputUnits = 4_194_304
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
            return allowed(providerId, try await Self.modelList(provider)).map {
                AIModel(id: $0.id, name: $0.name, reasoningLevels: $0.reasoningLevels,
                        group: provider.name, label: $0.name, images: $0.images)
            }
        }
        let connected = enabled
        guard !connected.isEmpty else { throw AIFailure("authentication", "Connect an AI provider in this app’s settings.") }
        var all: [AIModel] = []
        for provider in connected {
            all += allowed(provider.id, try await Self.modelList(provider)).map {
                AIModel(id: Self.combinedId(provider.id, $0.id), name: "\(provider.name) · \($0.name)",
                        reasoningLevels: $0.reasoningLevels, group: provider.name, label: $0.name, images: $0.images)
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
                      effort: String?, sessionId: String?, images: [AIImage] = []) throws -> String {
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
                let text = try await provider.generate(model: routed, instructions: instructions, input: input, effort: effort, images: images)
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
                  let inputModalities = architecture["input_modalities"] as? [String],
                  inputModalities.contains("text"),
                  (architecture["output_modalities"] as? [String])?.contains("text") == true else { return nil }
            if !allowPaid && !Self.isFree(row["pricing"] as? [String: Any]) { return nil }
            return AIModel(id: id, name: (row["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? id,
                           reasoningLevels: [], images: inputModalities.contains("image"))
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

    public func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage] = []) async throws -> String {
        if effort != nil { throw AIFailure("invalid_request", "OpenRouter reasoning options are not supported in this version.") }
        guard try await models().contains(where: { $0.id == model }) else {
            throw AIFailure("invalid_request", "This OpenRouter model is unavailable or excluded by your free-model setting.")
        }
        var messages: [[String: Any]] = []
        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { messages.append(["role": "system", "content": instructions]) }
        messages.append(["role": "user", "content": ChatCompletions.userContent(input, images: images)])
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

    public func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage] = []) async throws -> String {
        if effort != nil { throw AIFailure("invalid_request", "The custom endpoint has no reasoning levels.") }
        var messages: [[String: Any]] = []
        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { messages.append(["role": "system", "content": instructions]) }
        messages.append(["role": "user", "content": ChatCompletions.userContent(input, images: images)])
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

/// Google Gemini API via the official OpenAI-compatible endpoints (`v1beta/openai`).
public final class GeminiProvider: AIProvider {
    public let id = "gemini"
    public let name = "Gemini"
    let credentials: AICredentials
    let session: URLSession
    static let base = URL(string: "https://generativelanguage.googleapis.com/v1beta/openai")!
    private static let nonChatTokens = [
        "embedding", "imagen", "veo", "lyria", "aqa", "-tts", "native-audio", "robotics", "computer-use",
    ]
    private static let thinkingPrefixes = ["gemini-2.5-", "gemini-3", "gemini-4"]

    public init(credentials: AICredentials, session: URLSession = .shared) {
        self.credentials = credentials
        self.session = session
    }

    public var connected: Bool { !(credentials.geminiKey ?? "").isEmpty }

    public static func validKey(_ key: String) -> Bool {
        !key.isEmpty && key.utf16.count <= 8192 && key.unicodeScalars.allSatisfy { $0.value >= 33 && $0.value <= 126 }
    }

    static func reasoningLevels(_ slug: String) -> [String] {
        let lower = slug.lowercased()
        if lower.contains("-image") { return [] }
        return thinkingPrefixes.contains { lower.hasPrefix($0) } ? ["low", "medium", "high"] : []
    }

    func request(_ path: String, key: String) throws -> URLRequest {
        guard Self.validKey(key) else {
            throw AIFailure("authentication", "Gemini API key has an invalid format. Replace it in this app’s settings.")
        }
        var request = URLRequest(url: Self.base.appendingPathComponent(path))
        request.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        request.timeoutInterval = 600
        return request
    }

    func key() throws -> String {
        guard let key = credentials.geminiKey, !key.isEmpty else {
            throw AIFailure("authentication", "Add a Gemini API key in this app’s settings.")
        }
        return key
    }

    public func verify(key: String) async throws -> Int {
        let (data, response) = try await session.data(for: try request("models", key: key))
        try Self.check(response, data, verifying: true)
        return try Self.parseModels(data).count
    }

    public func models() async throws -> [AIModel] {
        let token = try key()
        let (data, response) = try await session.data(for: try request("models", key: token))
        try Self.check(response, data, verifying: true)
        return try Self.parseModels(data)
    }

    static func parseModels(_ data: Data) throws -> [AIModel] {
        guard let rows = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["data"] as? [[String: Any]] else {
            throw AIFailure("invalid_response", "Gemini sent an unexpected model list.")
        }
        var seen = Set<String>()
        let all = rows.compactMap { row -> AIModel? in
            guard let raw = (row["id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else { return nil }
            let slug = raw.hasPrefix("models/") ? String(raw.dropFirst("models/".count)) : raw
            guard !slug.isEmpty, slug.utf16.count <= 512, seen.insert(slug).inserted else { return nil }
            return AIModel(id: slug, name: slug, reasoningLevels: reasoningLevels(slug),
                           images: slug.lowercased().hasPrefix("gemini-") ? true : nil)
        }
        let filtered = all.filter { model in
            let lower = model.id.lowercased()
            return !nonChatTokens.contains { lower.contains($0) }
        }
        let result = filtered.isEmpty ? all : filtered
        guard !result.isEmpty else { throw AIFailure("permission", "Gemini returned no available models for this API key.") }
        return result
    }

    public func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage] = []) async throws -> String {
        guard let selected = try await models().first(where: { $0.id == model }) else {
            throw AIFailure("invalid_request", "Choose a model from the current Gemini model list.")
        }
        if let effort, !selected.reasoningLevels.contains(effort) {
            throw AIFailure("invalid_request", "This reasoning option is not supported for \(model).")
        }
        var messages: [[String: Any]] = []
        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { messages.append(["role": "system", "content": instructions]) }
        messages.append(["role": "user", "content": ChatCompletions.userContent(input, images: images)])
        var body: [String: Any] = ["model": model, "stream": false, "messages": messages]
        if let effort { body["reasoning_effort"] = effort }
        var request = try request("chat/completions", key: try key())
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data, verifying: false)
        return try ChatCompletions.text(data, service: "Gemini")
    }

    static func check(_ response: URLResponse, _ data: Data, verifying: Bool) throws {
        guard let status = (response as? HTTPURLResponse)?.statusCode else { throw AIFailure("network", "No response from Gemini.") }
        switch status {
        case 200..<300: return
        case _ where AIRefusal.matches(data): throw AIRefusal.failure("Gemini")
        case 400 where verifying: throw AIFailure("authentication", "Gemini API key is invalid or expired. Replace it in this app’s settings.")
        case 401: throw AIFailure("authentication", "Gemini API key is invalid or expired. Replace it in this app’s settings.")
        case 403: throw AIFailure("permission", "Gemini does not permit this request. Review your Google AI Studio API key and project access.")
        case 429: throw AIFailure("usage_limit", "Gemini quota or rate limit reached. Try again later or review your Google AI Studio quota.")
        case 400, 404, 422: throw AIFailure("invalid_request", "Gemini could not accept this model or request. Refresh models and check your selection.")
        default: throw AIFailure("service", "Gemini could not complete the request. Try again later.")
        }
    }
}

/// Anthropic Claude API (`https://api.anthropic.com/v1`: Models API + Messages API).
public final class ClaudeProvider: AIProvider {
    public let id = "claude"
    public let name = "Claude"
    let credentials: AICredentials
    let session: URLSession
    static let base = URL(string: "https://api.anthropic.com/v1")!
    static let apiVersion = "2026-10-21"
    static let maxTokens = 16_000
    static let fallbackBeta = "server-side-fallback-2026-07-01"
    static let serverFallbackModels: Set<String> = [
        "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5",
    ]
    private static let efforts = ["low", "medium", "high", "xhigh", "max"]
    private static let modelPageSize = 1000
    private static let maxModelPages = 5

    public init(credentials: AICredentials, session: URLSession = .shared) {
        self.credentials = credentials
        self.session = session
    }

    public var connected: Bool { !(credentials.claudeKey ?? "").isEmpty }

    public static func validKey(_ key: String) -> Bool {
        !key.isEmpty && key.utf16.count <= 8192 && key.unicodeScalars.allSatisfy { $0.value >= 33 && $0.value <= 126 }
    }

    func request(_ path: String, key: String, query: [URLQueryItem] = []) throws -> URLRequest {
        guard Self.validKey(key) else {
            throw AIFailure("authentication", "Claude API key has an invalid format. Replace it in this app’s settings.")
        }
        var components = URLComponents(url: Self.base.appendingPathComponent(path), resolvingAgainstBaseURL: false)!
        if !query.isEmpty { components.queryItems = query }
        var request = URLRequest(url: components.url!)
        request.setValue(key, forHTTPHeaderField: "x-api-key")
        request.setValue(Self.apiVersion, forHTTPHeaderField: "anthropic-version")
        request.timeoutInterval = 600
        return request
    }

    func key() throws -> String {
        guard let key = credentials.claudeKey, !key.isEmpty else {
            throw AIFailure("authentication", "Add a Claude API key in this app’s settings.")
        }
        return key
    }

    public func verify(key: String) async throws -> Int {
        try await fetchModels(token: key).count
    }

    public func models() async throws -> [AIModel] {
        try await fetchModels(token: try key())
    }

    private func fetchModels(token: String) async throws -> [AIModel] {
        var rows: [[String: Any]] = []
        var after: String?
        for _ in 0..<Self.maxModelPages {
            var query = [URLQueryItem(name: "limit", value: String(Self.modelPageSize))]
            if let after { query.append(URLQueryItem(name: "after_id", value: after)) }
            let (data, response) = try await session.data(for: try request("models", key: token, query: query))
            try Self.check(response, data)
            guard let page = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let pageRows = page["data"] as? [[String: Any]] else {
                throw AIFailure("invalid_response", "Claude sent an unexpected model list.")
            }
            rows.append(contentsOf: pageRows)
            let more = page["has_more"] as? Bool == true
            after = page["last_id"] as? String
            if !more || (after ?? "").isEmpty { break }
        }
        return try Self.parseModels(rows)
    }

    static func effortLevels(_ row: [String: Any]) -> [String] {
        guard let capabilities = row["capabilities"] as? [String: Any],
              let effort = capabilities["effort"] as? [String: Any],
              effort["supported"] as? Bool == true else { return [] }
        return efforts.filter { (effort[$0] as? [String: Any])?["supported"] as? Bool == true }
    }

    static func parseModels(_ rows: [[String: Any]]) throws -> [AIModel] {
        var seen = Set<String>()
        let models = rows.compactMap { row -> AIModel? in
            guard let id = (row["id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !id.isEmpty, id.utf16.count <= 512, seen.insert(id).inserted else { return nil }
            let display = (row["display_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let name = (display?.isEmpty == false ? display! : id)
            return AIModel(id: id, name: name, reasoningLevels: effortLevels(row), images: true)
        }
        guard !models.isEmpty else { throw AIFailure("permission", "Claude returned no available models for this API key.") }
        return models
    }

    static func body(model: String, instructions: String, input: String, effort: String?, fallback: Bool, images: [AIImage] = []) -> [String: Any] {
        var payload: [String: Any] = ["model": model, "max_tokens": maxTokens]
        if !instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { payload["system"] = instructions }
        let userContent: Any
        if images.isEmpty {
            userContent = input
        } else {
            var blocks: [[String: Any]] = images.map { image in
                ["type": "image", "source": ["type": "base64", "media_type": image.mimeType, "data": image.base64]]
            }
            if !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                blocks.append(["type": "text", "text": input])
            }
            userContent = blocks
        }
        payload["messages"] = [["role": "user", "content": userContent]]
        if let effort { payload["output_config"] = ["effort": effort] }
        if fallback { payload["fallbacks"] = "default" }
        return payload
    }

    public func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage] = []) async throws -> String {
        guard let selected = try await models().first(where: { $0.id == model }) else {
            throw AIFailure("invalid_request", "Choose a model from the current Claude model list.")
        }
        if let effort, !selected.reasoningLevels.contains(effort) {
            throw AIFailure("invalid_request", "This reasoning option is not supported for \(selected.name).")
        }
        let fallback = Self.serverFallbackModels.contains(model)
        var request = try request("messages", key: try key())
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if fallback { request.setValue(Self.fallbackBeta, forHTTPHeaderField: "anthropic-beta") }
        request.httpBody = try JSONSerialization.data(withJSONObject: Self.body(model: model, instructions: instructions, input: input, effort: effort, fallback: fallback, images: images))
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data)
        return try Self.parseText(data)
    }

    static func parseText(_ data: Data) throws -> String {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw AIFailure("invalid_response", "Claude sent something that is not a valid answer.")
        }
        switch object["stop_reason"] as? String {
        case "end_turn", "stop_sequence": break
        case "max_tokens", "model_context_window_exceeded":
            throw AIFailure("incomplete", "The answer was cut off at the model's output limit.")
        case "refusal":
            throw AIFailure("refused", "Claude declined this request.")
        default:
            throw AIFailure("invalid_response", "Claude did not return a complete response.")
        }
        guard let content = object["content"] as? [[String: Any]] else {
            throw AIFailure("invalid_response", "Claude sent an answer without text.")
        }
        let text = content.compactMap { block -> String? in
            guard block["type"] as? String == "text" else { return nil }
            return block["text"] as? String
        }.joined()
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw AIFailure("invalid_response", "Claude sent an answer without text.")
        }
        return text
    }

    static func check(_ response: URLResponse, _ data: Data) throws {
        guard let status = (response as? HTTPURLResponse)?.statusCode else { throw AIFailure("network", "No response from Claude.") }
        switch status {
        case 200..<300: return
        case _ where AIRefusal.matches(data): throw AIRefusal.failure("Claude")
        case 401: throw AIFailure("authentication", "Claude API key is invalid or was revoked. Replace it in this app’s settings.")
        case 402: throw AIFailure("usage_limit", "Your Claude Console organization has no credits left. Add credits in the Claude Console.")
        case 403: throw AIFailure("permission", "Claude does not permit this request for this API key.")
        case 429: throw AIFailure("usage_limit", "Claude rate or spend limit reached. Try again later or review your limits in the Claude Console.")
        case 400, 404, 413, 422: throw AIFailure("invalid_request", "Claude could not accept this model or request. Refresh models and check your selection.")
        case 529: throw AIFailure("service", "Claude is temporarily overloaded. Try again shortly.")
        default: throw AIFailure("service", "Claude could not complete the request. Try again later.")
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
    /// OpenAI-style user content: plain string when there are no images, or content parts when attached.
    static func userContent(_ input: String, images: [AIImage]) -> Any {
        guard !images.isEmpty else { return input }
        var parts: [[String: Any]] = []
        if !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            parts.append(["type": "text", "text": input])
        }
        for image in images {
            parts.append(["type": "image_url", "image_url": ["url": image.dataURL]])
        }
        return parts
    }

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
