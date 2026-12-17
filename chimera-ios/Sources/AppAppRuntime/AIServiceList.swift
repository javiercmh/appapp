import Foundation

/// What `ai.services` changes: the keys and choices kept natively for the app.
public protocol AIServiceStore: AICredentials {
    func saveKey(_ key: String, url: String?, provider: String) -> Bool
    func removeKey(_ provider: String) -> Bool
    func setAllowPaid(_ allow: Bool)
    func setExposure(_ exposure: String)
    func setDisabledProviders(_ providers: Set<String>)
    func setAllowedModels(_ models: [String]?, provider: String)
}

/// `ai.services`, so the page draws the whole settings UI itself, in Android's shapes. Nothing
/// returned is a secret. Permission to send prompts is withdrawn whenever the service that would
/// receive them, its key or its cost changes, which includes removing a service.
@MainActor
public final class AIServiceList {
    let engine: AIEngine
    let store: AIServiceStore
    /// Checks a key with its provider before it is stored.
    private let verify: (_ provider: String, _ key: String, _ url: String?) async throws -> Void
    /// False when the withdrawal could not be saved; nothing changes then.
    private let revokeConsent: () -> Bool
    private let changed: () -> Void

    public init(engine: AIEngine, store: AIServiceStore,
                verify: @escaping (String, String, String?) async throws -> Void,
                revokeConsent: @escaping () -> Bool, changed: @escaping () -> Void) {
        self.engine = engine
        self.store = store
        self.verify = verify
        self.revokeConsent = revokeConsent
        self.changed = changed
    }

    private static let names = ["openrouter": "OpenRouter", "custom": "Custom endpoint"]

    /// The page names a custom endpoint `custom`, `custom:new` or `custom:<id>`; this host keeps one.
    public func resolve(_ providerId: String) throws -> String {
        let id = providerId.hasPrefix("custom:") ? "custom" : providerId
        guard engine.providers.contains(where: { $0.id == id }) else { throw AIFailure("unknown_provider", "Unknown AI provider.") }
        return id
    }

    public func list() -> [String: Any] {
        let services: [[String: Any]] = engine.providers.compactMap { provider in
            // An endpoint that was never added is not a service yet.
            if provider.id == "custom" && !provider.connected { return nil }
            var item: [String: Any] = [
                "id": provider.id, "name": Self.names[provider.id] ?? provider.name, "kind": provider.id,
                "status": provider.connected ? "connected" : "not_connected", "connected": provider.connected,
                "enabled": provider.connected && !store.disabledProviders.contains(provider.id),
            ]
            if let models = store.allowedModels(provider.id) { item["models"] = models }
            if provider.id == "openrouter" {
                item["allowPaid"] = store.allowPaidOpenRouter
                item["keyUrl"] = "https://openrouter.ai/settings/keys"
            }
            if provider.id == "custom", let url = store.customBaseURL { item["url"] = url }
            return item
        }
        return ["services": services, "maxCustomEndpoints": engine.providers.contains { $0.id == "custom" } ? 1 : 0]
    }

    /// Exposes the only switched-on service, or all of them, and asks again when that changes.
    public func refreshExposure() {
        let ids = engine.enabled.map(\.id)
        let exposure = ids.count == 1 ? ids[0] : "combined"
        // If the withdrawal cannot be saved, the old choice stays; the engine refuses switched-off services.
        guard exposure != store.exposure, revokeConsent() else { return }
        store.setExposure(exposure)
    }

    private func askAgain() throws {
        guard revokeConsent() else { throw AIFailure("service", "Couldn’t save the change to the AI permission.") }
    }

    private func applied() {
        refreshExposure()
        changed()
    }

    public func saveKey(_ providerId: String, key: String, url: String?) async throws -> String {
        let id = try resolve(providerId)
        let key = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty, key.utf16.count <= 4096 else { throw AIFailure("empty_key", "Enter the API key.") }
        var address: String?
        if id == "custom" {
            let entered = url?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            guard let base = CustomEndpointProvider.validBase(entered.isEmpty ? store.customBaseURL ?? "" : entered) else {
                throw AIFailure("invalid_url", "Enter the server address, ending in /v1.")
            }
            address = base.absoluteString
        }
        try await verify(id, key, address)
        try Task.checkCancellation()
        try askAgain()
        guard store.saveKey(key, url: address, provider: id) else { throw AIFailure("service", "Couldn’t save the key on this device.") }
        store.setDisabledProviders(store.disabledProviders.subtracting([id]))
        applied()
        return id
    }

    public func disconnect(_ providerId: String) throws {
        let id = try resolve(providerId)
        try askAgain()
        guard store.removeKey(id) else { throw AIFailure("service", "Couldn’t remove the saved key.") }
        store.setDisabledProviders(store.disabledProviders.subtracting([id]))
        store.setAllowedModels(nil, provider: id)
        applied()
    }

    public func setEnabled(_ providerId: String, _ enabled: Bool) throws {
        let id = try resolve(providerId)
        let disabled = enabled ? store.disabledProviders.subtracting([id]) : store.disabledProviders.union([id])
        guard disabled != store.disabledProviders else { return }
        try askAgain()
        store.setDisabledProviders(disabled)
        applied()
    }

    public func setModels(_ providerId: String, _ models: [String]?) throws {
        store.setAllowedModels(models, provider: try resolve(providerId))
        changed()
    }

    public func setAllowPaid(_ allow: Bool) throws {
        guard allow != store.allowPaidOpenRouter else { return }
        try askAgain()
        store.setAllowPaid(allow)
        changed()
    }

    /// Everything the service offers, not only the chosen models.
    public func models(_ providerId: String) async throws -> [AIModel] {
        let id = try resolve(providerId)
        guard let provider = engine.providers.first(where: { $0.id == id }), provider.connected else {
            throw AIFailure("authentication", "Connect this AI service first.")
        }
        return try await provider.models()
    }
}
