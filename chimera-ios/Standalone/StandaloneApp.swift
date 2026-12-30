import AppAppCore
import AppAppRuntime
import SwiftUI

struct StandaloneConfig: Decodable {
    struct AI: Decodable { let providers: [String] }
    struct UI: Decodable { let settingsEntry: String? }
    let ai: AI?
    let ui: UI?

    var declaredProviders: [String] { ai?.providers ?? ["chatgpt", "openrouter", "gemini", "claude", "custom"] }
}

@MainActor
final class AppModel: ObservableObject {
    @Published private(set) var record: SubappRecord?
    @Published private(set) var launchError: String?
    /// The page's last theme, kept so the next launch starts in it before the page loads. "system" follows the phone.
    @Published var pageTheme = UserDefaults.standard.string(forKey: "pageTheme") {
        didSet { if pageTheme != oldValue { UserDefaults.standard.set(pageTheme, forKey: "pageTheme") } }
    }
    var dialogScheme: ColorScheme? { pageTheme == "light" ? .light : pageTheme == "dark" ? .dark : nil }
    let root: URL
    let settings: HostSettings
    let notifications: NotificationService
    let aiCredentials: KeychainCredentials
    let ai: AIEngine
    private(set) var config: StandaloneConfig?
    private var opening = false
    var providers: [String] { ai.providers.map(\.id) }
    var aiAvailable: Bool { !providers.isEmpty }
    var chatGPT: ChatGPTProvider? { ai.providers.first { $0.id == "chatgpt" } as? ChatGPTProvider }
    var dialogStyle: UIUserInterfaceStyle { dialogScheme == .dark ? .dark : dialogScheme == .light ? .light : .unspecified }
    private(set) lazy var services = AIServiceList(
        engine: ai, store: aiCredentials,
        verify: { [aiCredentials] provider, key, url in
            switch provider {
            case "custom": _ = try await CustomEndpointProvider(credentials: aiCredentials).verify(base: url ?? "", key: key)
            case "gemini": _ = try await GeminiProvider(credentials: aiCredentials).verify(key: key)
            case "claude": _ = try await ClaudeProvider(credentials: aiCredentials).verify(key: key)
            default: try await OpenRouterProvider(credentials: aiCredentials).verify(key: key)
            }
        },
        changed: { [unowned self] in connectionChanged() })
    var name: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? "App" }

    init() {
        root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Chimera", isDirectory: true)
        settings = HostSettings(file: root.appendingPathComponent("settings.json"))
        notifications = NotificationService()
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

        let supported: [AIProvider] = [
            ChatGPTProvider(store: credentials),
            OpenRouterProvider(credentials: credentials),
            GeminiProvider(credentials: credentials),
            ClaudeProvider(credentials: credentials),
            CustomEndpointProvider(credentials: credentials),
        ]
        let declared = config?.declaredProviders ?? []
        ai = AIEngine(credentials: credentials, providers: supported.filter { declared.contains($0.id) })
        ai.onFinished = { id, _ in
            NotificationCenter.default.post(name: .aiFinished, object: nil, userInfo: ["id": id])
        }
        notifications.displayName = { [weak self] _ in self?.name ?? "This app" }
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
            record = installed
            services.refreshExposure()
            UIApplication.shared.shortcutItems = config.ui?.settingsEntry == "none" ? [] : [SettingsShortcut.item]
            notifications.refreshAuthorization()
        } catch {
            launchError = error.localizedDescription
        }
    }

    func connectionChanged() {
        NotificationCenter.default.post(name: .aiConnection, object: nil)
    }
}

@main
struct StandaloneApp: App {
    @UIApplicationDelegateAdaptor(StandaloneDelegate.self) private var delegate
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
            .preferredColorScheme(model.dialogScheme)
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

    var body: some View {
        StandaloneRuntime(record: record, model: model)
            .ignoresSafeArea(.container, edges: .all)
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
