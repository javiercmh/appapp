import AppAppCore
import AppAppRuntime
import SwiftUI
import UserNotifications

struct StandaloneSettings: View {
    @ObservedObject var model: AppModel
    let record: SubappRecord
    let restored: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var notificationsAllowed = false
    @State private var authorization = UNAuthorizationStatus.notDetermined
    @State private var requesting = false

    var body: some View {
        NavigationStack {
            Form {
                if model.aiAvailable && (model.settingsSection == nil || model.providers.contains(model.settingsSection ?? "")) {
                    StandaloneAISettings(model: model, record: record)
                } else if !model.aiAvailable && model.config?.capabilities?.ai == true {
                    Section("AI") { Text("This build supports OpenRouter and custom HTTPS endpoints.") }
                }
                if model.notificationsAvailable && (model.settingsSection == nil || model.settingsSection == "notifications") {
                    Section("Notifications") {
                        Toggle("Allow notifications", isOn: Binding(
                            get: { notificationsAllowed },
                            set: { setNotifications($0) }
                        ))
                        .disabled(requesting)
                        if authorization == .denied {
                            Button("Open iOS notification settings") { _ = model.notifications.openSettings() }
                        }
                    }
                }
                if model.settingsSection == nil || model.settingsSection == "backup" {
                    StandaloneBackupSection(record: record) { restored() }
                }
            }
            .navigationTitle(["backup": "Backup & restore", "notifications": "Notifications", "custom": "Custom endpoint", "openrouter": "OpenRouter"][model.settingsSection ?? ""] ?? "App settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .task { await refreshNotifications() }
            .onChange(of: phase) { _, value in
                if value == .active { Task { await refreshNotifications() } }
            }
        }
    }

    private func refreshNotifications() async {
        guard model.notificationsAvailable else { return }
        let status = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        authorization = status
        notificationsAllowed = model.grants.isGranted(record.id, .notifications)
            && [.authorized, .provisional, .ephemeral].contains(status)
    }

    private func setNotifications(_ allow: Bool) {
        if allow {
            if authorization == .denied {
                // Remember the user's app-level choice when they switch to system Settings.
                model.grants.set(record.id, .notifications, true)
                _ = model.notifications.openSettings()
                return
            }
            requesting = true
            model.notifications.requestSystemAuthorization { permitted in
                model.grants.set(record.id, .notifications, permitted)
                requesting = false
                Task { await refreshNotifications() }
            }
        } else {
            model.grants.set(record.id, .notifications, false)
            model.notifications.revoked(appId: record.id)
            notificationsAllowed = false
        }
    }
}

private struct StandaloneAISettings: View {
    @ObservedObject var model: AppModel
    let record: SubappRecord
    @State private var provider: String
    @State private var connected: Bool
    @State private var consented: Bool
    @State private var allowPaid: Bool
    @State private var limit: Int
    @State private var endpoint: String
    @State private var key = ""
    @State private var status: String?
    @State private var verification: Task<Void, Never>?

    init(model: AppModel, record: SubappRecord) {
        self.model = model
        self.record = record
        let current = model.settingsSection ?? model.settings.aiExposure
        _provider = State(initialValue: current)
        _connected = State(initialValue: model.ai.providers.first { $0.id == current }?.connected == true)
        _consented = State(initialValue: model.grants.isGranted(record.id, .ai))
        _allowPaid = State(initialValue: model.settings.openRouterAllowPaid)
        _limit = State(initialValue: model.settings.aiStartLimitPerMinute)
        _endpoint = State(initialValue: model.aiCredentials.customBaseURL ?? "")
    }

    var body: some View {
        Section {
            if model.settingsSection == nil {
                Picker("Provider", selection: Binding(get: { provider }, set: selectProvider)) {
                    ForEach(model.ai.providers, id: \.id) { item in
                        Text(item.name).tag(item.id)
                    }
                }
            } else if connected && provider != model.settings.aiExposure {
                Button("Use this provider") { activateProvider() }
            }
            LabeledContent("Connection", value: connected ? "Connected" : "Disconnected")
            if provider == "custom" {
                TextField("HTTPS endpoint (https://host/v1)", text: $endpoint)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
            }
            SecureField(provider == "custom" ? "Custom endpoint API key" : "OpenRouter API key", text: $key)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            Button(verification != nil ? "Verifying…" : "Verify and connect") { connect() }
                .disabled(key.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            if connected {
                Button("Disconnect", role: .destructive) { disconnect() }
            }
            if provider == "openrouter" {
                Toggle("Allow paid OpenRouter models", isOn: Binding(get: { allowPaid }, set: setPaidModels))
            }
            Stepper(limit == 0 ? "Unlimited requests per minute" : "\(limit) requests per minute",
                    value: $limit, in: 0...60)
                .onChange(of: limit) { _, value in model.settings.aiStartLimitPerMinute = value }
            if consented {
                Button("Revoke permission to send prompts", role: .destructive) {
                    _ = revokePermission()
                }
            }
            if let status { Text(status).font(.footnote).accessibilityLabel(status) }
        } header: {
            Text("AI")
        } footer: {
            Text("Your API key is stored in this device’s Keychain. \(model.name) asks for permission before sending your first prompt to the selected provider.")
        }
        .disabled(verification != nil)
        .onDisappear { verification?.cancel() }
    }

    private func connectionChanged() {
        connected = model.ai.providers.first { $0.id == provider }?.connected == true
        model.connectionChanged()
    }

    private func revokePermission() -> Bool {
        guard model.revokeAI() else {
            status = "Couldn’t save the change to your AI permission."
            return false
        }
        consented = false
        return true
    }

    private func activateProvider() {
        guard revokePermission() else { return }
        model.settings.aiExposure = provider
        guard model.settings.aiExposure == provider else {
            status = "Couldn’t save the selected provider."
            return
        }
        connectionChanged()
    }

    private func selectProvider(_ value: String) {
        guard value != provider, revokePermission() else { return }
        model.settings.aiExposure = value
        guard model.settings.aiExposure == value else {
            status = "Couldn’t save the selected provider."
            return
        }
        provider = value
        key = ""
        endpoint = model.aiCredentials.customBaseURL ?? ""
        status = nil
        connectionChanged()
    }

    private func setPaidModels(_ value: Bool) {
        guard revokePermission() else { return }
        model.settings.openRouterAllowPaid = value
        allowPaid = model.settings.openRouterAllowPaid
        status = allowPaid == value ? nil : "Couldn’t save the paid-model setting."
        model.connectionChanged()
    }

    private func disconnect() {
        let account = provider == "custom" ? "customConnection" : "openrouter"
        guard KeychainCredentials.write(account, nil) else {
            status = "Couldn’t remove the saved connection from the Keychain."
            return
        }
        _ = revokePermission()
        key = ""
        if provider == "custom" { endpoint = "" }
        status = nil
        connectionChanged()
    }

    private func connect() {
        let enteredKey = key.trimmingCharacters(in: .whitespacesAndNewlines)
        let base = CustomEndpointProvider.validBase(endpoint)
        guard provider != "custom" || base != nil else {
            status = "Enter an HTTPS endpoint such as https://host/v1."
            return
        }
        status = nil
        verification = Task { @MainActor in
            defer { verification = nil }
            do {
                let account: String
                let value: String
                if provider == "custom", let base {
                    let custom = CustomEndpointProvider(credentials: model.aiCredentials)
                    _ = try await custom.verify(base: base.absoluteString, key: enteredKey)
                    account = "customConnection"
                    value = String(decoding: try JSONEncoder().encode(["url": base.absoluteString, "key": enteredKey]), as: UTF8.self)
                } else {
                    try await OpenRouterProvider(credentials: model.aiCredentials).verify(key: enteredKey)
                    account = "openrouter"
                    value = enteredKey
                }
                try Task.checkCancellation()
                guard revokePermission() else { return }
                guard KeychainCredentials.write(account, value) else {
                    status = "Couldn’t save the connection in this device’s Keychain."
                    return
                }
                key = ""
                model.settings.aiExposure = provider
                connectionChanged()
                status = "Connection verified and saved."
            } catch is CancellationError {
                return
            } catch let failure as AIFailure {
                status = failure.message
            } catch {
                if !Task.isCancelled { status = "Couldn’t verify this connection. \(error.localizedDescription)" }
            }
        }
    }
}
