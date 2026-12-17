import AppAppCore
import AppAppRuntime
import SwiftUI
import WebKit

/// Hosts one RuntimeSession. Rotation and size changes resize the web view without reloading.
@MainActor
final class RuntimeController: UIViewController, RuntimeHost {
    let record: SubappRecord
    unowned let model: AppModel
    private(set) var session: RuntimeSession?
    private var keyboardVisible = false
    private var channels: [RuntimeChannel] = []

    init(record: SubappRecord, model: AppModel) {
        self.record = record
        self.model = model
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        #if CHIMERA_STANDALONE
        let notifications = model.notificationsAvailable ? model.notifications : nil
        let aiAvailable = model.aiAvailable
        #else
        let notifications = model.notifications
        let aiAvailable = true
        #endif
        channels = HostChannels.make(for: record, model: model, presenter: self, aiAvailable: aiAvailable)
        #if CHIMERA_STANDALONE
        if model.config?.ui?.settingsEntry == "integrated" {
            channels.append(SettingsChannel(model: model, presenter: self))
        }
        #endif
        let session = RuntimeSession(record: record, grants: model.grants, notifications: notifications,
                                     storageDirectory: model.root, channels: channels)
        session.host = self
        session.onPageFinished = { [weak self] _ in self?.publishInsets() }
        self.session = session
        Task {
            let web = await session.makeWebView()
            web.translatesAutoresizingMaskIntoConstraints = false
            web.scrollView.contentInsetAdjustmentBehavior = .never
            web.isOpaque = false
            view.addSubview(web)
            NSLayoutConstraint.activate([
                web.leadingAnchor.constraint(equalTo: view.leadingAnchor),
                web.trailingAnchor.constraint(equalTo: view.trailingAnchor),
                web.topAnchor.constraint(equalTo: view.topAnchor),
                web.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            ])
            session.load()
        }
        NotificationCenter.default.addObserver(self, selector: #selector(keyboard(_:)), name: UIResponder.keyboardWillShowNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(keyboard(_:)), name: UIResponder.keyboardWillHideNotification, object: nil)
    }

    func close() {
        for channel in channels { (channel as? ClosableChannel)?.close() }
        channels.removeAll()
    }

    @objc private func keyboard(_ note: Notification) {
        keyboardVisible = note.name == UIResponder.keyboardWillShowNotification
        publishInsets()
    }

    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        publishInsets()
    }

    /// The App² bar consumes the top inset, as on Android while the toolbar is visible.
    private func publishInsets() {
        let insets = view.safeAreaInsets
        session?.pushInsets(top: insets.top, right: insets.right, bottom: insets.bottom, left: insets.left, imeVisible: keyboardVisible)
    }

    // MARK: RuntimeHost

    func openExternal(_ url: URL) { UIApplication.shared.open(url) }

    func javaScriptAlert(_ message: String, completion: @escaping () -> Void) {
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in completion() })
        present(alert, animated: true)
    }

    func javaScriptConfirm(_ message: String, completion: @escaping (Bool) -> Void) {
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completion(false) })
        alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in completion(true) })
        present(alert, animated: true)
    }

    func javaScriptPrompt(_ message: String, defaultText: String?, completion: @escaping (String?) -> Void) {
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addTextField { $0.text = defaultText }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completion(nil) })
        alert.addAction(UIAlertAction(title: "OK", style: .default) { [weak alert] _ in completion(alert?.textFields?.first?.text ?? "") })
        present(alert, animated: true)
    }
}
