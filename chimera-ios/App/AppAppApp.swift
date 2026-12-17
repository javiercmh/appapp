import AppAppCore
import SwiftUI

@main
struct AppAppApp: App {
    @StateObject private var model = AppModel()
    @ObservedObject private var pending = PendingOpen.shared
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            LibraryView()
                .environmentObject(model)
                .onOpenURL { url in handle(url) }
                .onChange(of: phase) { _, phase in if phase == .active { model.notifications.refreshAuthorization() } }
                .onAppear { model.notifications.presenter = { UIApplication.shared.topViewController } }
                .onReceive(pending.$id.compactMap { $0 }) { id in pending.id = nil; model.open(id: id) }
        }
    }

    /// `appapp://subapp/<id>` opens a subapp (shortcuts, notifications); a shared ZIP is imported.
    private func handle(_ url: URL) {
        if url.scheme == "appapp", url.host == "subapp" {
            model.open(id: url.lastPathComponent)
        } else if url.isFileURL, url.pathExtension.lowercased() == "zip" {
            model.importZip(url)
        }
    }
}

extension UIApplication {
    var topViewController: UIViewController? {
        let scenes = connectedScenes.compactMap { $0 as? UIWindowScene }
        var top = scenes.flatMap(\.windows).first { $0.isKeyWindow }?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}
