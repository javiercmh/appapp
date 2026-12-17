import UIKit

/// The Home Screen "Settings" action, the counterpart of Android's launcher shortcut.
enum SettingsShortcut {
    static let type = "app2.settings"
    static let requested = Notification.Name("app2.settings.requested")
    /// Kept until a loaded page can be asked.
    static var pending = false

    static var item: UIApplicationShortcutItem {
        UIApplicationShortcutItem(type: type, localizedTitle: "Settings", localizedSubtitle: nil,
                                  icon: UIApplicationShortcutIcon(systemImageName: "gearshape"))
    }

    static func handle(_ item: UIApplicationShortcutItem) {
        guard item.type == type else { return }
        pending = true
        NotificationCenter.default.post(name: requested, object: nil)
    }
}

final class StandaloneDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, configurationForConnecting session: UISceneSession,
                     options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        if let item = options.shortcutItem { SettingsShortcut.handle(item) }
        let configuration = UISceneConfiguration(name: nil, sessionRole: session.role)
        configuration.delegateClass = StandaloneSceneDelegate.self
        return configuration
    }
}

final class StandaloneSceneDelegate: NSObject, UIWindowSceneDelegate {
    func windowScene(_ windowScene: UIWindowScene, performActionFor shortcutItem: UIApplicationShortcutItem,
                     completionHandler: @escaping (Bool) -> Void) {
        SettingsShortcut.handle(shortcutItem)
        completionHandler(true)
    }
}
