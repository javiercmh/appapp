import AppAppCore
import AppAppRuntime
import UIKit

/// Only the bundled main frame can request a native sheet. Never serialize credentials or account labels.
@MainActor
final class SettingsChannel: RuntimeChannel {
    let name = "AppSettings"
    unowned let model: AppModel
    weak var presenter: UIViewController?

    init(model: AppModel, presenter: UIViewController) {
        self.model = model
        self.presenter = presenter
    }

    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard case .success(let request)? = ChannelMessages.parse(message, maxBytes: 2048) else { return }
        if let theme = request.options["theme"] as? String, ["dark", "light"].contains(theme) {
            model.dialogScheme = theme == "light" ? .light : .dark
        }
        if request.action == "theme" {
            reply(ChannelMessages.value(request.id, true))
            return
        }
        if request.action == "permissionState" {
            // Calendar triggers are exact on iOS, so there is no separate alarm permission.
            reply(ChannelMessages.value(request.id, ["notifications": model.notifications.systemAuthorized, "exactAlarms": true]))
            return
        }
        let providers = model.aiAvailable ? model.ai.providers : []
        if request.action == "status" {
            let items: [[String: Any]] = providers.map {
                ["id": $0.id, "name": $0.name, "connected": $0.connected, "enabled": $0.connected]
            }
            let aiGranted = model.record.map { model.grants.isGranted($0.id, .ai) } ?? false
            reply(ChannelMessages.value(request.id, [
                "providers": items,
                "active": model.settings.aiExposure,
                "aiGranted": aiGranted,
                "notifications": true,
                "selfPermissions": false,
                "backup": true,
                "permissions": false
            ]))
            return
        }
        let provider = request.options["provider"] as? String ?? ""
        let section = request.action == "provider" ? provider : request.action
        let permitted = request.action == "backup" ||
            request.action == "notifications" ||
            (request.action == "provider" && providers.contains { $0.id == provider })
        guard permitted, !model.showSettings, UIApplication.shared.applicationState == .active,
              presenter?.view.window != nil, presenter?.presentedViewController == nil else {
            reply(ChannelMessages.error(request.id, ChannelError("unavailable", "Cannot open settings.")))
            return
        }
        model.settingsSection = section
        model.showSettings = true
        reply(ChannelMessages.value(request.id, true))
    }
}
