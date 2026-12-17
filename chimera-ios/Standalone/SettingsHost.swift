import AppAppCore
import AppAppRuntime
import UIKit
import UniformTypeIdentifiers

/// System pickers and settings behind the page's own settings screens.
@MainActor
final class StandaloneSettingsHost: NSObject, SettingsHost, UIDocumentPickerDelegate {
    let record: SubappRecord
    unowned let model: AppModel
    weak var presenter: UIViewController?
    private var picked: ((URL?) -> Void)?
    private var activation: NSObjectProtocol?

    init(record: SubappRecord, model: AppModel, presenter: UIViewController) {
        self.record = record
        self.model = model
        self.presenter = presenter
    }

    var settingsProviders: [[String: Any]] {
        model.services.list()["services"] as? [[String: Any]] ?? []
    }
    var activeProvider: String { model.settings.aiExposure }
    var aiActive: Bool { model.ai.requests.values.contains { $0.appId == record.id && !$0.done } }
    var notificationsAllowed: Bool { model.notifications.systemAuthorized }
    func themeChanged(_ theme: String) { model.dialogScheme = theme == "light" ? .light : .dark }

    func openNotificationSettings(returned: @escaping () -> Void) -> Bool {
        Task { @MainActor in
            if await model.notifications.authorizationUndetermined() {
                model.notifications.requestSystemAuthorization { _ in returned() }
            } else {
                openSystemSettings(returned: returned)
            }
        }
        return true
    }

    private func openSystemSettings(returned: @escaping () -> Void) {
        // The page was already answered, so it still gets the state if nothing could be opened.
        guard model.notifications.openSettings() else { returned(); return }
        if let activation { NotificationCenter.default.removeObserver(activation) }
        activation = NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, let observer = self.activation else { return }
                NotificationCenter.default.removeObserver(observer)
                self.activation = nil
                self.model.notifications.refreshAuthorization()
                // The state is read asynchronously; report once it has arrived.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.3, execute: returned)
            }
        }
    }

    private var canPresent: Bool {
        UIApplication.shared.applicationState == .active && presenter?.view.window != nil && presenter?.presentedViewController == nil
    }

    private func present(_ picker: UIDocumentPickerViewController, then: @escaping (URL?) -> Void) {
        picked = then
        picker.delegate = self
        picker.overrideUserInterfaceStyle = model.dialogStyle
        presenter?.present(picker, animated: true)
    }

    func exportBackup(_ data: Data, completion: @escaping (Result<String?, Error>) -> Void) -> Bool {
        guard canPresent else { return false }
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("backup-\(UUID().uuidString)", isDirectory: true)
        let staged = folder.appendingPathComponent("Backup.json")
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try data.write(to: staged)
        } catch {
            completion(.failure(error))
            return true
        }
        present(UIDocumentPickerViewController(forExporting: [staged], asCopy: true)) { url in
            try? FileManager.default.removeItem(at: folder)
            completion(.success(url?.lastPathComponent))
        }
        return true
    }

    func chooseBackup(completion: @escaping (Result<Data?, Error>) -> Void) -> Bool {
        guard canPresent else { return false }
        present(UIDocumentPickerViewController(forOpeningContentTypes: [.json], asCopy: true)) { url in
            guard let url else { completion(.success(nil)); return }
            completion(Result {
                defer { try? FileManager.default.removeItem(at: url) }
                let file = try FileHandle(forReadingFrom: url)
                defer { try? file.close() }
                // One byte past the limit is enough for the check to refuse it.
                return try file.read(upToCount: StandaloneWorkspace.maxBackupBytes + 1) ?? Data()
            })
        }
        return true
    }

    private func finish(_ url: URL?) {
        let completion = picked
        picked = nil
        completion?(url)
    }

    nonisolated func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        Task { @MainActor in self.finish(urls.first) }
    }

    nonisolated func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        Task { @MainActor in self.finish(nil) }
    }
}
