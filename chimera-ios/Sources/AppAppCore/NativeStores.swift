import Foundation

/// A small JSON dictionary file written atomically; the backing for native state that lives
/// outside every workspace (key-value state, grants, reminders, settings).
public final class JSONFileStore: @unchecked Sendable {
    public let file: URL
    private let lock = NSLock()
    private var cache: [String: Any]?

    public init(file: URL) { self.file = file }

    private func load() -> [String: Any] {
        if let cache { return cache }
        let value = (try? Data(contentsOf: file)).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
        cache = value
        return value
    }

    public func value(_ key: String) -> Any? {
        lock.lock(); defer { lock.unlock() }
        return load()[key]
    }

    public func all() -> [String: Any] {
        lock.lock(); defer { lock.unlock() }
        return load()
    }

    @discardableResult
    public func update(_ change: (inout [String: Any]) -> Void) -> Bool {
        lock.lock(); defer { lock.unlock() }
        var next = load()
        change(&next)
        do {
            try WorkspaceFiles.atomicWrite(file, try JSONSerialization.data(withJSONObject: next, options: [.sortedKeys]))
            cache = next
            return true
        } catch { return false }
    }

    public func removeFile() {
        lock.lock(); defer { lock.unlock() }
        try? FileManager.default.removeItem(at: file)
        cache = [:]
    }
}

/// `saveState`/`loadState` storage (Android's per-app SharedPreferences), one file per app in its
/// native directory, so deleting the app deletes it and exports never include it.
public final class SubappStateStore {
    let store: JSONFileStore
    public init(record: SubappRecord) { store = JSONFileStore(file: record.nativeDirectory.appendingPathComponent("state.json")) }

    public func save(_ key: String, _ value: String) -> Bool { store.update { $0[key] = value } }
    public func load(_ key: String, _ fallback: String) -> String { store.value(key) as? String ?? fallback }
    public func remove(_ key: String) -> Bool { store.update { $0[key] = nil } }
    public func clear() -> Bool { store.update { $0.removeAll() } }
}

public enum SubappCapability: String, CaseIterable, Sendable {
    case ai
}

/// The user's consent to send a subapp's prompts to a third-party AI provider, keyed by stable ID and
/// stored outside every workspace (App Store guideline 5.1.2). Notifications follow the system
/// permission and Internet access needs none, so neither has an app-level grant.
public final class SubappGrants: @unchecked Sendable {
    let store: JSONFileStore
    public init(file: URL) { store = JSONFileStore(file: file) }

    public func granted(_ appId: String) -> Set<SubappCapability> {
        let raw = store.value("grants_\(appId)") as? String ?? ""
        return Set(raw.split(separator: ",").compactMap { SubappCapability(rawValue: String($0)) })
    }

    public func isGranted(_ appId: String, _ capability: SubappCapability) -> Bool { granted(appId).contains(capability) }

    @discardableResult
    public func set(_ appId: String, _ capability: SubappCapability, _ value: Bool) -> Bool {
        var next = granted(appId)
        if value { next.insert(capability) } else { next.remove(capability) }
        guard next != granted(appId) else { return false }
        let encoded = SubappCapability.allCases.filter(next.contains).map(\.rawValue).joined(separator: ",")
        return store.update { $0["grants_\(appId)"] = encoded.isEmpty ? nil : encoded }
    }

    public func clear(_ appId: String) { store.update { $0["grants_\(appId)"] = nil } }
}

/// Host settings that Android keeps in `AppSettingsManager`.
public final class HostSettings: @unchecked Sendable {
    let store: JSONFileStore
    public init(file: URL) { store = JSONFileStore(file: file) }

    public var maxHistorySnapshots: Int {
        get { (store.value("maxHistorySnapshots") as? Int).map { min(max($0, 1), 20) } ?? 4 }
        set { store.update { $0["maxHistorySnapshots"] = newValue } }
    }

    public var aiExposure: String {
        get { store.value("aiExposure") as? String ?? "chatgpt" }
        set { store.update { $0["aiExposure"] = newValue } }
    }

    public var openRouterAllowPaid: Bool {
        get { store.value("openRouterAllowPaid") as? Bool ?? false }
        set { store.update { $0["openRouterAllowPaid"] = newValue } }
    }

    public var disabledAIProviders: Set<String> {
        get { Set(store.value("aiDisabled") as? [String] ?? []) }
        set { store.update { $0["aiDisabled"] = newValue.sorted() } }
    }

    public func allowedAIModels(_ providerId: String) -> [String]? { store.value("aiModels.\(providerId)") as? [String] }
    public func setAllowedAIModels(_ providerId: String, _ models: [String]?) {
        store.update { $0["aiModels.\(providerId)"] = models }
    }

    public func string(_ key: String) -> String? { store.value(key) as? String }
    public func setString(_ key: String, _ value: String?) { store.update { $0[key] = value } }
}

/// Appends runtime logs to the workspace's bounded `app.log` on a serial queue.
public final class AppLog: @unchecked Sendable {
    public let workspace: URL
    private let queue = DispatchQueue(label: "app2.log")
    public var mirror: ((String) -> Void)?

    public init(workspace: URL) { self.workspace = workspace }

    static let stamp: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss.SSS"
        return formatter
    }()

    public func write(_ message: String) {
        let line = "[\(Self.stamp.string(from: Date()))] \(message)\n"
        mirror?(message)
        queue.async { [workspace] in
            WorkspaceOperations.shared.withLock(workspace) {
                try? WorkspaceFiles(root: workspace).appendBounded("app.log", line)
            }
        }
    }

    public func flush() { queue.sync {} }
}
