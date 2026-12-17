import Foundation

public enum ArgType: Sendable { case string, int, boolean }

/// Platform notification services the storage bridge needs. The iOS app implements it with
/// UserNotifications; tests use a fake.
public protocol NotificationHost: AnyObject {
    /// Whether the system currently allows App² to show alerts (cached, synchronous).
    var systemAuthorized: Bool { get }
    /// Asks the system for permission; the answer arrives later.
    func requestSystemAuthorization(completion: @escaping (Bool) -> Void)
    /// Shows the native "Allow notifications for <app>?" dialog.
    func askGrant(appId: String, completion: @escaping (Bool) -> Void)
    func post(appId: String, id: Int32, title: String, message: String) -> Bool
    func schedule(appId: String, id: Int32, atMillis: Int64, title: String, message: String) -> Bool
    func cancelScheduled(appId: String, id: Int32)
    func cancelDelivered(appId: String, id: Int32)
    func openSettings() -> Bool
}

/// Native side of `window.AndroidStorage` / `AndroidMemory` / `AndroidNotification`. Only
/// `methods` are reachable from JavaScript, and calls are validated against their parameter types
/// exactly like Android's token-gated dispatcher: wrong count or type is an error, strings accept
/// numbers and booleans, integers truncate toward zero and saturate to Int32.
public final class StorageBridge: @unchecked Sendable {
    public let appId: String
    public let workspace: URL
    let state: SubappStateStore
    let grants: SubappGrants
    weak var notifications: NotificationHost?
    let log: (String) -> Void
    public var onSelectionMenuSuppressed: ((Bool) -> Void)?
    public var storageDirectory: URL

    private let policy: StandaloneWorkspace.Policy?
    private var workspaceVersion: Int64
    private var notificationGrantAsked = false

    public init(record: SubappRecord, grants: SubappGrants, notifications: NotificationHost?, storageDirectory: URL,
                log: @escaping (String) -> Void) {
        policy = record.standalonePolicy
        appId = record.id
        workspace = record.workspace
        state = SubappStateStore(record: record)
        self.grants = grants
        self.notifications = notifications
        self.storageDirectory = storageDirectory
        self.log = log
        workspaceVersion = WorkspaceOperations.shared.version(record.workspace)
    }

    /// Call when a new document starts loading: refreshes the generation the page may write to and
    /// re-arms the once-per-page notification prompt.
    public func pageStarted() {
        workspaceVersion = WorkspaceOperations.shared.version(workspace)
        notificationGrantAsked = false
    }

    var unavailable: Bool {
        WorkspaceOperations.shared.isBusy(workspace) || workspaceVersion != WorkspaceOperations.shared.version(workspace)
    }

    public struct Method {
        public let params: [ArgType]
        let invoke: (StorageBridge, [Any]) -> Any
    }

    /// The complete JavaScript surface.
    public static let methods: [String: Method] = {
        let s = ArgType.string, i = ArgType.int
        func m(_ params: ArgType..., invoke: @escaping (StorageBridge, [Any]) -> Any) -> Method { Method(params: params, invoke: invoke) }
        return [
            "saveState": m(s, s) { $0.saveState($1[0] as! String, $1[1] as! String) },
            "loadState": m(s, s) { $0.loadState($1[0] as! String, $1[1] as! String) },
            "removeState": m(s) { $0.state.remove($1[0] as! String) },
            "clearAllState": m { b, _ in b.state.clear() },
            "writeFile": m(s, s) { $0.writeFile($1[0] as! String, $1[1] as! String) },
            "readFile": m(s) { $0.readFile($1[0] as! String) },
            "writeFileBase64": m(s, s) { $0.writeFileBase64($1[0] as! String, $1[1] as! String) },
            "readFileBase64": m(s) { $0.readFileBase64($1[0] as! String) },
            "fileExists": m(s) { $0.fileExists($1[0] as! String) },
            "deleteFile": m(s) { $0.deleteFile($1[0] as! String) },
            "listFiles": m { b, _ in b.listFiles() },
            "getStorageStats": m { b, _ in b.storageStats() },
            "getWorkspaceFiles": m { b, _ in b.listFiles() },
            "readWorkspaceFile": m(s) { $0.readFile($1[0] as! String) },
            "writeWorkspaceFile": m(s, s) { $0.writeFile($1[0] as! String, $1[1] as! String) },
            "workspaceFileExists": m(s) { $0.fileExists($1[0] as! String) },
            "hasNotificationPermission": m { b, _ in b.hasNotificationPermission() },
            "requestNotificationPermission": m { b, _ in b.requestNotificationPermission() },
            "setSelectionMenuSuppressed": m(.boolean) { $0.setSelectionMenuSuppressed($1[0] as! Bool) },
            "openNotificationSettings": m { b, _ in b.notifications?.openSettings() ?? false },
            "showNotification": m(s, s) { $0.showNotification($1[0] as! String, $1[1] as! String) },
            "showNotificationWithId": m(i, s, s) { $0.showNotification(id: $1[0] as! Int32, $1[1] as! String, $1[2] as! String) },
            "scheduleNotification": m(i, s, s, s) { $0.schedule($1[0] as! Int32, $1[1] as! String, $1[2] as! String, $1[3] as! String) },
            "cancelScheduledNotification": m(i) { $0.cancelScheduled($1[0] as! Int32) },
            "canScheduleExactNotifications": m { _, _ in true },
            "requestExactNotificationPermission": m { _, _ in true },
            "openExactAlarmSettings": m { _, _ in true },
            "cancelNotification": m(i) { $0.cancelDelivered($1[0] as! Int32) },
        ]
    }()

    public static var arity: [String: Int] { methods.mapValues { $0.params.count } }

    /// Dispatches one call; returns `{"ok":true,"value":...}` or `{"ok":false,"error":"..."}`.
    public func call(method: String, argsJSON: String) -> String {
        guard let target = Self.methods[method] else { return Self.failure("Method not found") }
        guard let args = Self.parseArgs(target.params, argsJSON) else { return Self.failure("Invalid arguments for \(method)") }
        return Self.success(target.invoke(self, args))
    }

    static func parseArgs(_ params: [ArgType], _ json: String) -> [Any]? {
        guard let array = JSON.parse(json) as? [Any], array.count == params.count else { return nil }
        var result: [Any] = []
        for (type, value) in zip(params, array) {
            guard let coerced = coerce(type, value) else { return nil }
            result.append(coerced)
        }
        return result
    }

    static func isBool(_ number: NSNumber) -> Bool { CFGetTypeID(number) == CFBooleanGetTypeID() }

    static func coerce(_ type: ArgType, _ value: Any) -> Any? {
        switch type {
        case .string:
            if let text = value as? String { return text }
            if let number = value as? NSNumber {
                if isBool(number) { return number.boolValue ? "true" : "false" }
                return jsonNumberText(number)
            }
            return nil
        case .boolean:
            if let number = value as? NSNumber, isBool(number) { return number.boolValue }
            return nil
        case .int:
            guard let number = value as? NSNumber, !isBool(number) else { return nil }
            let double = number.doubleValue
            guard double.isFinite else { return nil }
            return Int32(min(max(double.rounded(.towardZero), Double(Int32.min)), Double(Int32.max)))
        }
    }

    /// Gson renders a JSON number argument as its literal text (`42`, `1.5`).
    static func jsonNumberText(_ number: NSNumber) -> String {
        let double = number.doubleValue
        if double == double.rounded(), abs(double) < 1e15 { return String(Int64(double)) }
        return number.stringValue
    }

    static func success(_ value: Any) -> String {
        JSON.string(["ok": true, "value": value]) ?? failure("Unserializable result")
    }

    public static func failure(_ error: String) -> String { JSON.string(["ok": false, "error": error])! }

    // MARK: - State

    func saveState(_ key: String, _ value: String) -> Bool {
        let saved = state.save(key, value)
        log(saved ? "[Storage] Saved state key '\(key)' (\(value.utf16.count) chars)" : "[Storage Error] Failed to save key '\(key)'")
        return saved
    }

    func loadState(_ key: String, _ fallback: String) -> String {
        let value = state.load(key, fallback)
        log("[Storage] Loaded state key '\(key)' (\(value.utf16.count) chars)")
        return value
    }

    // MARK: - Files

    private func withFiles<T>(_ failure: T, _ body: (BridgeWorkspaceFiles) -> T) -> T {
        if unavailable { return failure }
        return WorkspaceOperations.shared.withLock(workspace) {
            if unavailable { return failure }
            try? FileManager.default.createDirectory(at: workspace, withIntermediateDirectories: true)
            return body(BridgeWorkspaceFiles(root: workspace, log: log))
        }
    }

    public func writeFile(_ path: String, _ content: String) -> Bool { (policy?.allows(path) ?? true) && withFiles(false) { $0.writeText(path, content) } }
    public func readFile(_ path: String) -> String { withFiles("") { $0.readText(path) } }
    public func writeFileBase64(_ path: String, _ base64: String) -> Bool { (policy?.allows(path) ?? true) && withFiles(false) { $0.writeBase64(path, base64) } }
    public func readFileBase64(_ path: String) -> String { withFiles("") { $0.readBase64(path) } }
    public func fileExists(_ path: String) -> Bool { withFiles(false) { $0.exists(path) } }
    public func deleteFile(_ path: String) -> Bool { (policy?.allows(path) ?? true) && withFiles(false) { $0.delete(path) } }
    public func listFiles() -> String { withFiles("[]") { $0.listJSON() } }

    public func storageStats() -> String {
        withFiles("{}") { files in
            let entries = files.list()
            // Standalone shows disk capacity only in native settings. Keep the web API shape.
            let values = policy == nil ? try? storageDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeTotalCapacityKey, .volumeAvailableCapacityKey]) : nil
            let usable = values?.volumeAvailableCapacityForImportantUsage ?? Int64(values?.volumeAvailableCapacity ?? 0)
            let object: [String: Any] = [
                "freeSpaceBytes": Int64(values?.volumeAvailableCapacity ?? 0),
                "totalSpaceBytes": Int64(values?.volumeTotalCapacity ?? 0),
                "usableSpaceBytes": usable,
                "appFilesCount": entries.count,
                "appFilesBytes": entries.reduce(Int64(0)) { $0 + $1.size },
                "filesDir": workspace.path,
            ]
            return JSON.string(object) ?? "{}"
        }
    }

    // MARK: - Notifications

    var notificationsGranted: Bool { grants.isGranted(appId, .notifications) }

    func hasNotificationPermission() -> Bool { (notifications?.systemAuthorized ?? false) && notificationsGranted }

    /// Asks for this subapp's grant first (once per page load), then for the system permission.
    /// Returns true only when both are already in place.
    func requestNotificationPermission() -> Bool {
        if !notificationsGranted { askNotificationGrant(); return false }
        if notifications?.systemAuthorized == true { return true }
        notifications?.requestSystemAuthorization { _ in }
        return false
    }

    private func askNotificationGrant() {
        guard !notificationGrantAsked, let host = notifications else { return }
        notificationGrantAsked = true
        host.askGrant(appId: appId) { [weak self] allowed in
            guard let self else { return }
            guard allowed else { self.log("[Notification] Notifications were not allowed for this app."); return }
            self.grants.set(self.appId, .notifications, true)
            self.log("[Notification] Notifications allowed for this app.")
            if !host.systemAuthorized { host.requestSystemAuthorization { _ in } }
        }
    }

    func setSelectionMenuSuppressed(_ suppressed: Bool) -> Bool {
        guard let callback = onSelectionMenuSuppressed else { return false }
        callback(suppressed)
        return true
    }

    func showNotification(_ title: String, _ message: String) -> Bool {
        showNotification(id: Int32(Int64(Date().timeIntervalSince1970 * 1000) % 100_000), title, message)
    }

    func showNotification(id: Int32, _ title: String, _ message: String) -> Bool {
        guard notificationsGranted else {
            log("[Notification Warning] Cannot post notification: not allowed for this app yet.")
            askNotificationGrant()
            return false
        }
        guard let host = notifications, host.systemAuthorized else {
            log("[Notification Warning] Cannot post notification: permission not granted.")
            notifications?.requestSystemAuthorization { _ in }
            return false
        }
        let posted = host.post(appId: appId, id: id, title: title, message: message)
        if posted { log("[Notification] Posted notification #\(id): '\(title)' - '\(message)'") }
        return posted
    }

    func schedule(_ id: Int32, _ trigger: String, _ title: String, _ message: String) -> Bool {
        guard let value = Double(trigger.trimmingCharacters(in: .whitespaces)), value.isFinite else {
            log("[Notification Warning] Ignored schedule #\(id): trigger time is missing or in the past.")
            return false
        }
        let at = Int64(value)
        guard at > Int64(Date().timeIntervalSince1970 * 1000) else {
            log("[Notification Warning] Ignored schedule #\(id): trigger time is missing or in the past.")
            return false
        }
        guard notificationsGranted else {
            log("[Notification Warning] Cannot schedule #\(id): notifications are not allowed for this app yet.")
            askNotificationGrant()
            return false
        }
        let scheduled = notifications?.schedule(appId: appId, id: id, atMillis: at, title: title, message: message) ?? false
        log(scheduled ? "[Notification] Scheduled #\(id) for \(at): '\(title)'" : "[Notification Error] Could not schedule #\(id)")
        return scheduled
    }

    func cancelScheduled(_ id: Int32) -> Bool {
        notifications?.cancelScheduled(appId: appId, id: id)
        log("[Notification] Cancelled scheduled notification #\(id)")
        return true
    }

    func cancelDelivered(_ id: Int32) -> Bool {
        notifications?.cancelDelivered(appId: appId, id: id)
        log("[Notification] Cancelled notification #\(id)")
        return true
    }
}
