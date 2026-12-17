import AppAppCore
import AppAppRuntime
import SwiftUI
import UserNotifications

/// App-wide state: the library, native stores and platform services. Paths live in Application
/// Support, which is backed up by iCloud/Finder device backups but never shown in Files.
@MainActor
final class AppModel: ObservableObject {
    struct Item: Identifiable, Equatable {
        let record: SubappRecord
        var metadata: SubappMetadata
        var id: String { record.id }
    }

    @Published private(set) var items: [Item] = []
    @Published var libraryError: String?
    @Published var notice: String?
    @Published var busy: String?
    @Published var openApp: SubappRecord?

    let root: URL
    let repository: SubappRepository
    let grants: SubappGrants
    let settings: HostSettings
    let notifications: NotificationService
    let aiCredentials: KeychainCredentials
    let ai: AIEngine

    init() {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        root = support.appendingPathComponent("AppApp", isDirectory: true)
        #if DEBUG
        // UI tests start from an empty library (their own simulator data only).
        if ProcessInfo.processInfo.arguments.contains("--ui-testing-reset") { try? FileManager.default.removeItem(at: root) }
        #endif
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let template = Bundle.main.url(forResource: "starter_template", withExtension: nil)
        repository = SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: template)
        grants = SubappGrants(file: root.appendingPathComponent("grants.json"))
        settings = HostSettings(file: root.appendingPathComponent("settings.json"))
        notifications = NotificationService(grants: grants)
        aiCredentials = KeychainCredentials(settings: settings)
        ai = AIEngine(credentials: aiCredentials, providers: [OpenRouterProvider(credentials: aiCredentials),
                                                              CustomEndpointProvider(credentials: aiCredentials)])
        ai.onFinished = { id, _ in NotificationCenter.default.post(name: .aiFinished, object: nil, userInfo: ["id": id]) }
        notifications.displayName = { [weak self] id in self?.items.first { $0.id == id }?.metadata.name ?? "This app" }
        notifications.onOpen = { [weak self] id in self?.open(id: id) }
        repository.onDeleted = { [weak self] id in self?.cleanUp(deleted: id) }
        refresh()
    }

    func refresh() {
        do {
            let records = try repository.ensureInitialized()
            items = records.map { Item(record: $0, metadata: SubappMetadata.load(workspace: $0.workspace)) }
            libraryError = nil
        } catch {
            libraryError = "\(error)"
        }
        notifications.refreshAuthorization()
    }

    func open(id: String) {
        if let record = repository.resolve(id) { openApp = record }
    }

    /// Runs file work off the main thread and reports the outcome.
    func perform(_ label: String, _ work: @escaping @Sendable () throws -> String?) {
        guard busy == nil else { return }
        busy = label
        Task.detached {
            let result = Result { try work() }
            await MainActor.run {
                self.busy = nil
                switch result {
                case .success(let message): self.notice = message
                case .failure(let error): self.notice = "\(error)"
                }
                self.refresh()
            }
        }
    }

    func createStarter() {
        let repository = repository
        perform("Creating app") { _ = try repository.createStarter(); return "Created a new Starter Demo." }
    }

    func importZip(_ url: URL) {
        let repository = repository
        perform("Importing ZIP") {
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            // Copy first: the provider's file may be slow or vanish while we read it.
            let local = FileManager.default.temporaryDirectory.appendingPathComponent("import-\(UUID().uuidString).zip")
            try FileManager.default.copyItem(at: url, to: local)
            defer { try? FileManager.default.removeItem(at: local) }
            _ = try repository.importZip(local)
            return "Imported. The app starts offline; allow Internet in its Permissions if it needs the web."
        }
    }

    func importGitHub(_ link: String) {
        guard busy == nil else { return }
        busy = "Importing from GitHub"
        let repository = repository
        Task {
            do {
                _ = try await repository.importGitHub(link)
                notice = "Imported. The app starts offline; allow Internet in its Permissions if it needs the web."
            } catch { notice = "\(error)" }
            busy = nil
            refresh()
        }
    }

    func delete(_ id: String) {
        let repository = repository
        perform("Deleting app") { try repository.delete(id) ? "App deleted." : "The app could not be deleted." }
    }

    func move(from source: IndexSet, to destination: Int) {
        var ids = items.map(\.id)
        ids.move(fromOffsets: source, toOffset: destination)
        do { try repository.reorder(ids) } catch { notice = "\(error)" }
        refresh()
    }

    /// Builds a ZIP of selected files in the temporary directory for the share sheet / exporter.
    func exportZip(_ record: SubappRecord, files: [String], name: String) throws -> URL {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let archive = directory.appendingPathComponent("\(WorkspacePackage.sanitizePackageName(name)).zip")
        try? FileManager.default.removeItem(at: archive)
        try WorkspaceOperations.shared.withLock(record.workspace) {
            try WorkspacePackage.export(workspace: record.workspace, selected: files, to: archive)
        }
        return archive
    }

    func backupAll() throws -> URL {
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyy-MM-dd-HHmmss"
        let archive = FileManager.default.temporaryDirectory.appendingPathComponent("app2-subapps-\(formatter.string(from: Date())).zip")
        try repository.backupAll(to: archive)
        return archive
    }

    func restoreBackup(_ url: URL) {
        let repository = repository
        perform("Restoring backup") {
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let local = FileManager.default.temporaryDirectory.appendingPathComponent("restore-\(UUID().uuidString).zip")
            try FileManager.default.copyItem(at: url, to: local)
            defer { try? FileManager.default.removeItem(at: local) }
            let restored = try repository.restoreBackup(local)
            return "Restored \(restored.count) app(s) as new copies."
        }
    }

    private func cleanUp(deleted id: String) {
        Task { @MainActor in
            grants.clear(id)
            ai.cancelApp(id)
            notifications.cancelAll(appId: id)
            await RuntimeSession.removeDataStore(for: id)
        }
    }
}
