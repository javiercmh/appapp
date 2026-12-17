import AppAppCore
import AppAppRuntime
import SwiftUI

struct StandaloneConfig: Decodable {
    struct Capabilities: Decodable {
        let ai: Bool
        let notifications: Bool
        let network: Bool
    }
    struct AI: Decodable { let providers: [String] }
    struct UI: Decodable { let settingsEntry: String? }
    let capabilities: Capabilities?
    let ai: AI?
    let ui: UI?

    var declaredProviders: [String] { ai?.providers ?? ["chatgpt", "openrouter", "custom"] }
}

@MainActor
final class AppModel: ObservableObject {
    @Published private(set) var record: SubappRecord?
    @Published private(set) var launchError: String?
    @Published var dialogScheme: ColorScheme?
    var settingsSection: String?
    @Published var showSettings = false
    let root: URL
    let settings: HostSettings
    let grants: SubappGrants
    let notifications: NotificationService
    let aiCredentials: KeychainCredentials
    let ai: AIEngine
    private(set) var config: StandaloneConfig?
    private var opening = false
    var providers: [String] { ai.providers.map(\.id) }
    var aiAvailable: Bool { config?.capabilities?.ai == true && !providers.isEmpty }
    var notificationsAvailable: Bool { config?.capabilities?.notifications == true }
    var name: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? "App" }

    init() {
        root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Chimera", isDirectory: true)
        grants = SubappGrants(file: root.appendingPathComponent("grants.json"))
        settings = HostSettings(file: root.appendingPathComponent("settings.json"))
        notifications = NotificationService(grants: grants)
        let credentials = KeychainCredentials(settings: settings)
        aiCredentials = credentials
        do {
            guard let url = Bundle.main.url(forResource: "HostConfig", withExtension: "json") else {
                throw CocoaError(.fileNoSuchFile)
            }
            config = try JSONDecoder().decode(StandaloneConfig.self, from: Data(contentsOf: url))
        } catch {
            launchError = "Could not read the bundled host configuration. \(error.localizedDescription)"
        }

        let supported: [AIProvider] = [OpenRouterProvider(credentials: credentials), CustomEndpointProvider(credentials: credentials)]
        let declared = config?.declaredProviders ?? []
        ai = AIEngine(credentials: credentials, providers: supported.filter { declared.contains($0.id) })
        ai.onFinished = { id, _ in
            NotificationCenter.default.post(name: .aiFinished, object: nil, userInfo: ["id": id])
        }
        notifications.displayName = { [weak self] _ in self?.name ?? "This app" }
        notifications.onOpen = { [weak self] _ in self?.showSettings = false }
        notifications.presenter = {
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            var top = scenes.first { $0.activationState == .foregroundActive }?.keyWindow?.rootViewController
            while let presented = top?.presentedViewController { top = presented }
            return top
        }
    }

    func open() async {
        guard let config, record == nil, !opening else { return }
        // Not "Payload": the iOS installer treats a top-level Payload folder as an IPA and refuses the app.
        guard let payload = Bundle.main.url(forResource: "SubappPayload", withExtension: nil) else {
            launchError = "The app's bundled files are missing."
            return
        }
        opening = true
        launchError = nil
        defer { opening = false }
        do {
            let root = root
            let installed = try await Task.detached {
                try StandaloneWorkspace.open(payload: payload, root: root)
            }.value
            let network = config.capabilities?.network == true
            grants.set(installed.id, .network, network)
            guard grants.isGranted(installed.id, .network) == network else {
                throw CocoaError(.fileWriteUnknown)
            }
            if !aiAvailable || !providers.contains(settings.aiExposure) {
                grants.set(installed.id, .ai, false)
                guard !grants.isGranted(installed.id, .ai) else { throw CocoaError(.fileWriteUnknown) }
                if let first = providers.first { settings.aiExposure = first }
            }
            if !notificationsAvailable && grants.isGranted(installed.id, .notifications) {
                grants.set(installed.id, .notifications, false)
                notifications.revoked(appId: installed.id)
            }
            record = installed
            notifications.refreshAuthorization()
        } catch {
            launchError = error.localizedDescription
        }
    }

    @discardableResult
    func revokeAI() -> Bool {
        guard let record else { return false }
        grants.set(record.id, .ai, false)
        ai.cancelApp(record.id)
        return !grants.isGranted(record.id, .ai)
    }

    func connectionChanged() {
        NotificationCenter.default.post(name: .aiConnection, object: nil)
    }
}

@main
struct StandaloneApp: App {
    @StateObject private var model = AppModel()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            Group {
                if let record = model.record {
                    StandaloneScreen(model: model, record: record)
                } else if let error = model.launchError {
                    ContentUnavailableView {
                        Label("Couldn’t open \(model.name)", systemImage: "exclamationmark.triangle")
                    } description: {
                        Text(error)
                    } actions: {
                        if model.config != nil { Button("Try again") { Task { await model.open() } } }
                    }
                } else {
                    ProgressView("Opening \(model.name)…")
                }
            }
            .task { await model.open() }
            .onChange(of: phase) { _, value in
                if value == .active { model.notifications.refreshAuthorization() }
            }
        }
    }
}

private struct StandaloneScreen: View {
    @ObservedObject var model: AppModel
    let record: SubappRecord
    @State private var revision = 0

    var body: some View {
        VStack(spacing: 0) {
            if !["none", "integrated"].contains(model.config?.ui?.settingsEntry ?? "menu") {
                HStack {
                    Spacer()
                    Button { model.showSettings = true } label: {
                        Image(systemName: "gearshape").frame(width: 44, height: 44)
                    }
                    .accessibilityLabel("App settings")
                    .accessibilityIdentifier("standalone_settings")
                }
                .padding(.horizontal, 4)
                .background(.bar)
            }
            StandaloneRuntime(record: record, model: model)
                .id(revision)
                .ignoresSafeArea(.container, edges: [.horizontal, .bottom])
        }
        .sheet(isPresented: $model.showSettings, onDismiss: {
            model.settingsSection = nil
            model.connectionChanged()
        }) {
            StandaloneSettings(model: model, record: record) {
                revision += 1
            }
            .preferredColorScheme(model.dialogScheme)
        }
    }
}

private struct StandaloneRuntime: UIViewControllerRepresentable {
    let record: SubappRecord
    let model: AppModel

    func makeUIViewController(context: Context) -> RuntimeController {
        RuntimeController(record: record, model: model)
    }

    func updateUIViewController(_ controller: RuntimeController, context: Context) {}

    static func dismantleUIViewController(_ controller: RuntimeController, coordinator: ()) {
        controller.close()
    }
}
