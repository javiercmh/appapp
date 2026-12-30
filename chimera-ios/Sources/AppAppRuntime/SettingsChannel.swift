import AppAppCore
import Foundation

/// The native parts behind `window.AppSettings`. The page draws every settings screen.
@MainActor
public protocol SettingsHost: AnyObject {
    var settingsProviders: [[String: Any]] { get }
    var activeProvider: String { get }
    var aiActive: Bool { get }
    var notificationsAllowed: Bool { get }
    /// "dark", "light", or "system" when the page follows the phone.
    func themeChanged(_ theme: String)
    /// Opens the system's notification settings; `returned` runs when the app is active again.
    func openNotificationSettings(returned: @escaping () -> Void) -> Bool
    /// Each picker reports false when it cannot open now.
    func exportBackup(_ data: Data, completion: @escaping (Result<String?, Error>) -> Void) -> Bool
    func chooseBackup(completion: @escaping (Result<Data?, Error>) -> Void) -> Bool
}

/// `window.AppSettings`, with Android's actions, shapes and backup error codes. Credentials never
/// cross it.
@MainActor
public final class SettingsChannel: RuntimeChannel {
    public let name = "AppSettings"
    let record: SubappRecord
    let host: SettingsHost
    private var chosen: (token: String, data: Data)?
    private var restoreResult: [String: Any]?
    private var picking = false

    public init(record: SubappRecord, host: SettingsHost) {
        self.record = record
        self.host = host
    }

    public func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard case .success(let request)? = ChannelMessages.parse(message, maxBytes: 2048) else { return }
        let id = request.id
        func value(_ value: Any) { reply(ChannelMessages.value(id, value)) }
        func fail(_ code: String, _ text: String) { reply(ChannelMessages.error(id, ChannelError(code, text))) }
        if let theme = request.options["theme"] as? String, ["dark", "light"].contains(theme) {
            host.themeChanged(request.options["followSystem"] as? Bool == true ? "system" : theme)
        }
        let permissions: [String: Any] = ["notifications": host.notificationsAllowed, "exactAlarms": true]
        switch request.action {
        case "theme":
            value(true)
        case "status":
            let backup = StandaloneWorkspace.canBackup(record)
            value(["providers": host.settingsProviders, "active": host.activeProvider, "aiGranted": true,
                   "notifications": true, "backup": backup, "dataBackup": backup,
                   "permissions": false, "selfPermissions": false])
        case "permissionState":
            // Calendar triggers are exact on iOS, so there is no separate alarm permission.
            value(permissions)
        case "setPermission":
            value(permissions.merging(["reload": false]) { _, new in new })
        case "notifications", "permissions":
            let opened = host.openNotificationSettings { [weak self, weak session] in
                guard let self, let session else { return }
                for event in ["app2:settings", "chimera:settings"] { session.dispatch(event: event, detailJSON: "null") }
                session.dispatch(event: "app2:notifperm", detailJSON: "{\"granted\":\(self.host.notificationsAllowed)}")
            }
            if opened { value(true) } else { fail("unavailable", "Cannot open settings.") }
        case "exportData", "chooseRestore", "applyRestore", "restoreResult":
            backup(request.action, token: request.options["token"] as? String, session: session, value: value, fail: fail)
        case "provider", "backup":
            fail("unavailable", "This app draws its own settings.")
        default:
            fail("invalid_request", "Unknown settings action.")
        }
    }

    private func backup(_ action: String, token: String?, session: RuntimeSession,
                        value: @escaping (Any) -> Void, fail: @escaping (String, String) -> Void) {
        guard StandaloneWorkspace.canBackup(record) else { fail("unavailable", "Data backup is unavailable for this app."); return }
        if action == "restoreResult" {
            value(restoreResult ?? ["none": true])
            restoreResult = nil
            return
        }
        guard !picking else { fail("busy", "Another backup operation is open."); return }
        if action != "exportData" && host.aiActive { fail("ai_active", "Wait for the AI request to finish first."); return }
        func failed(_ error: Error) {
            if let error = error as? StandaloneWorkspace.BackupError { fail(error.code, error.message) }
            else { fail("failed", "The backup failed.") }
        }
        // Workspaces hold audio and images, so reading, checking and copying them stay off the main thread.
        // `picking` stays set until the work is done, so a second call answers `busy`.
        let record = record
        switch action {
        case "exportData":
            picking = true
            Task { [weak self] in
                do {
                    let data = try await Task.detached { try StandaloneWorkspace.backup(record) }.value
                    guard let self else { return }
                    let opened = host.exportBackup(data) { [weak self] result in
                        self?.picking = false
                        switch result {
                        case .success(let name?): value(["saved": true, "name": name])
                        case .success(nil): value(["cancelled": true])
                        case .failure(let error): failed(error)
                        }
                    }
                    if !opened { picking = false; fail("not_visible", "Open the app to back up its data.") }
                } catch {
                    self?.picking = false
                    failed(error)
                }
            }
        case "chooseRestore":
            picking = true
            let opened = host.chooseBackup { [weak self] result in
                Task {
                    defer { self?.picking = false }
                    do {
                        guard let data = try result.get() else { value(["cancelled": true]); return }
                        let files = try await Task.detached { try StandaloneWorkspace.inspect(data, for: record) }.value
                        let token = UUID().uuidString.lowercased()
                        self?.chosen = (token, data)
                        value(["token": token, "files": files])
                    } catch { failed(error) }
                }
            }
            if !opened { picking = false; fail("not_visible", "Open the app to restore its data.") }
        default:
            guard let choice = chosen, choice.token == token else { fail("expired", "Choose the backup file again."); return }
            chosen = nil
            picking = true
            Task { [weak self, weak session] in
                defer { self?.picking = false }
                do {
                    try await Task.detached { try StandaloneWorkspace.restore(choice.data, to: record) }.value
                    self?.restoreResult = ["restored": true]
                    value(["restored": true])
                    session?.reload()
                } catch { failed(error) }
            }
        }
    }
}
