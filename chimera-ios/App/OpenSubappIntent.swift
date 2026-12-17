import AppAppCore
import AppIntents
import Foundation

/// Lets Shortcuts, Spotlight and Siri open a specific subapp. Adding the shortcut to the Home
/// Screen gives each subapp its own icon: the iOS counterpart of Android's pinned shortcuts.
struct SubappEntity: AppEntity {
    static var typeDisplayRepresentation: TypeDisplayRepresentation = "Subapp"
    static var defaultQuery = SubappQuery()
    let id: String
    let name: String
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(name)") }
}

struct SubappQuery: EntityQuery {
    static func all() -> [SubappEntity] {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let repository = SubappRepository(root: support.appendingPathComponent("AppApp/subapps"), starterTemplate: nil)
        return ((try? repository.list()) ?? []).map { SubappEntity(id: $0.id, name: SubappMetadata.load(workspace: $0.workspace).name) }
    }

    func entities(for identifiers: [String]) async throws -> [SubappEntity] { Self.all().filter { identifiers.contains($0.id) } }
    func suggestedEntities() async throws -> [SubappEntity] { Self.all() }
}

struct OpenSubappIntent: AppIntent {
    static var title: LocalizedStringResource = "Open Subapp"
    static var description = IntentDescription("Opens one of your App² apps.")
    static var openAppWhenRun = true

    @Parameter(title: "App") var app: SubappEntity

    @MainActor
    func perform() async throws -> some IntentResult {
        PendingOpen.shared.id = app.id
        return .result()
    }
}

/// The intent runs before or alongside the UI; the library opens the requested app when ready.
@MainActor
final class PendingOpen: ObservableObject {
    static let shared = PendingOpen()
    @Published var id: String?
}

struct AppAppShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: OpenSubappIntent(), phrases: ["Open \(\.$app) in \(.applicationName)"], shortTitle: "Open Subapp", systemImageName: "app")
    }
}
