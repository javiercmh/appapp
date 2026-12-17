import AppAppCore
import AppAppRuntime
import SwiftUI
import UserNotifications

/// UserNotifications implementation of the bridge's notification host. Identifiers are scoped by
/// subapp (`app2.<id>.<n>`), so apps cannot replace or cancel each other's notifications.
@MainActor
final class NotificationService: NSObject, @preconcurrency NotificationHost, UNUserNotificationCenterDelegate {
    private let center = UNUserNotificationCenter.current()
    private let grants: SubappGrants
    private(set) var systemAuthorized = false
    var displayName: (String) -> String = { _ in "This app" }
    var onOpen: ((String) -> Void)?
    var presenter: (() -> UIViewController?)?

    init(grants: SubappGrants) {
        self.grants = grants
        super.init()
        center.delegate = self
    }

    static func identifier(_ appId: String, _ id: Int32) -> String { "app2.\(appId).\(id)" }

    func refreshAuthorization() {
        center.getNotificationSettings { settings in
            let authorized = settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional
            Task { @MainActor in self.systemAuthorized = authorized }
        }
    }

    func requestSystemAuthorization(completion: @escaping (Bool) -> Void) {
        center.requestAuthorization(options: [.alert, .sound, .badge]) { granted, _ in
            Task { @MainActor in
                self.systemAuthorized = granted
                completion(granted)
            }
        }
    }

    func askGrant(appId: String, completion: @escaping (Bool) -> Void) {
        let name = displayName(appId)
        let alert = UIAlertController(title: "Allow notifications for \(name)?",
                                      message: "\(name) can show notifications and reminders, including while it is closed. You can change this later in the app's Permissions.",
                                      preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Don't allow", style: .cancel) { _ in completion(false) })
        alert.addAction(UIAlertAction(title: "Allow", style: .default) { _ in completion(true) })
        guard let controller = presenter?() else { completion(false); return }
        controller.present(alert, animated: true)
    }

    private func content(appId: String, title: String, message: String) -> UNMutableNotificationContent {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = message
        content.sound = .default
        content.threadIdentifier = appId
        content.userInfo = ["appId": appId]
        return content
    }

    func post(appId: String, id: Int32, title: String, message: String) -> Bool {
        let request = UNNotificationRequest(identifier: Self.identifier(appId, id), content: content(appId: appId, title: title, message: message), trigger: nil)
        center.add(request)
        return true
    }

    /// Calendar-time triggers fire while the app is closed and survive reboots without re-arming.
    func schedule(appId: String, id: Int32, atMillis: Int64, title: String, message: String) -> Bool {
        guard systemAuthorized else { return false }
        let date = Date(timeIntervalSince1970: Double(atMillis) / 1000)
        let components = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
        let trigger = UNCalendarNotificationTrigger(dateMatching: components, repeats: false)
        let request = UNNotificationRequest(identifier: Self.identifier(appId, id), content: content(appId: appId, title: title, message: message), trigger: trigger)
        center.add(request)
        return true
    }

    func cancelScheduled(appId: String, id: Int32) { center.removePendingNotificationRequests(withIdentifiers: [Self.identifier(appId, id)]) }
    func cancelDelivered(appId: String, id: Int32) { center.removeDeliveredNotifications(withIdentifiers: [Self.identifier(appId, id)]) }

    func cancelAll(appId: String) {
        let prefix = "app2.\(appId)."
        center.getPendingNotificationRequests { requests in
            let ids = requests.map(\.identifier).filter { $0.hasPrefix(prefix) }
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: ids)
        }
        center.getDeliveredNotifications { delivered in
            let ids = delivered.map(\.request.identifier).filter { $0.hasPrefix(prefix) }
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ids)
        }
    }

    /// Revoking the grant removes the app's pending reminders, as on Android.
    func revoked(appId: String) { cancelAll(appId: appId) }

    func openSettings() -> Bool {
        guard let url = URL(string: UIApplication.openNotificationSettingsURLString) else { return false }
        UIApplication.shared.open(url)
        return true
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        guard let appId = response.notification.request.content.userInfo["appId"] as? String else { return }
        await MainActor.run { self.onOpen?(appId) }
    }
}
