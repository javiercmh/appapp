import AppAppCore
import AppAppRuntime
import SwiftUI
import UniformTypeIdentifiers

struct LibraryView: View {
    @EnvironmentObject var model: AppModel
    @State private var showNew = false
    @State private var showSettings = false
    @State private var importing = false
    @State private var permissionsFor: AppModel.Item?
    @State private var exportFor: AppModel.Item?
    @State private var editFor: AppModel.Item?
    @State private var deleteFor: AppModel.Item?
    @State private var githubPrompt = false
    @State private var githubLink = ""

    var body: some View {
        NavigationStack {
            List {
                if let error = model.libraryError {
                    Section {
                        Text(error).foregroundStyle(.red)
                        Button("Recover library") { _ = try? model.repository.recoverLibrary(); model.refresh() }
                    }
                }
                Section {
                    ForEach(model.items) { item in
                        row(item)
                    }
                    .onMove(perform: model.move)
                } header: {
                    Text(model.items.count == 1 ? "1 app" : "\(model.items.count) apps")
                }
            }
            .navigationTitle("App²")
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { EditButton().accessibilityIdentifier("library_reorder") }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button { showSettings = true } label: { Image(systemName: "gearshape") }
                        .accessibilityIdentifier("action_settings")
                    Button { showNew = true } label: { Image(systemName: "plus") }
                        .accessibilityIdentifier("new_app")
                }
            }
            .overlay { if let busy = model.busy { ProgressView(busy).padding().background(.regularMaterial, in: .rect(cornerRadius: 12)) } }
            .confirmationDialog("New app", isPresented: $showNew) {
                Button("Start from template") { model.createStarter() }.accessibilityIdentifier("create_starter")
                Button("Choose ZIP file") { importing = true }.accessibilityIdentifier("import_zip")
                Button("Import from GitHub") { githubPrompt = true }.accessibilityIdentifier("import_github")
            } message: {
                Text("Create an editable Starter Demo, or install an app archive. Imported apps start offline.")
            }
            .alert("Import from GitHub", isPresented: $githubPrompt) {
                TextField("https://github.com/owner/repo/tree/main/folder", text: $githubLink)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                Button("Import") { model.importGitHub(githubLink); githubLink = "" }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("Paste a public repository link, or a folder link. The folder must contain index.html.")
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.zip]) { result in
                if case .success(let url) = result { model.importZip(url) }
            }
            .alert("Delete app?", isPresented: Binding(get: { deleteFor != nil }, set: { if !$0 { deleteFor = nil } }), presenting: deleteFor) { item in
                Button("Delete", role: .destructive) { model.delete(item.id) }
                Button("Cancel", role: .cancel) {}
            } message: { item in
                Text("\(item.metadata.name), its files, settings and reminders will be removed from this device.")
            }
            .alert(model.notice ?? "", isPresented: Binding(get: { model.notice != nil }, set: { if !$0 { model.notice = nil } })) {
                Button("OK", role: .cancel) {}
            }
            .sheet(item: $permissionsFor) { item in PermissionsView(item: item) }
            .sheet(item: $exportFor) { item in ExportView(item: item) }
            .sheet(isPresented: $showSettings) { SettingsView() }
            .fullScreenCover(item: $editFor) { item in EditorView(record: item.record) }
            .fullScreenCover(item: $model.openApp) { record in RuntimeScreen(record: record) }
        }
    }

    private func row(_ item: AppModel.Item) -> some View {
        Button { model.openApp = item.record } label: {
            HStack(spacing: 14) {
                AppIcon(item: item)
                VStack(alignment: .leading, spacing: 3) {
                    Text(item.metadata.name).font(.headline).foregroundStyle(.primary)
                    if let description = item.metadata.description {
                        Text(description).font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                    }
                }
                Spacer()
            }
            .padding(.vertical, 4)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("app_card")
        .contextMenu { menu(item) }
        .swipeActions {
            Button(role: .destructive) { deleteFor = item } label: { Label("Delete", systemImage: "trash") }
            Button { exportFor = item } label: { Label("Share", systemImage: "square.and.arrow.up") }
        }
    }

    @ViewBuilder
    private func menu(_ item: AppModel.Item) -> some View {
        Button { model.openApp = item.record } label: { Label("Open", systemImage: "play") }
        Button { editFor = item } label: { Label("Edit", systemImage: "chevron.left.forwardslash.chevron.right") }
            .accessibilityIdentifier("edit_app")
        Button { exportFor = item } label: { Label("Share", systemImage: "square.and.arrow.up") }
            .accessibilityIdentifier("share_app")
        Button { permissionsFor = item } label: { Label("Permissions", systemImage: "hand.raised") }
            .accessibilityIdentifier("permissions_app")
        Button(role: .destructive) { deleteFor = item } label: { Label("Delete", systemImage: "trash") }
    }
}

struct AppIcon: View {
    let item: AppModel.Item
    var body: some View {
        Group {
            if let path = item.metadata.iconPath, case .valid(_, let url) = WorkspaceFiles.resolve(root: item.record.workspace, rawPath: path),
               let image = UIImage(contentsOfFile: url.path) {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Text(String(item.metadata.name.prefix(1)).uppercased())
                    .font(.title2.bold()).foregroundStyle(.white)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(LinearGradient(colors: [.blue, .purple], startPoint: .topLeading, endPoint: .bottomTrailing))
            }
        }
        .frame(width: 48, height: 48)
        .clipShape(.rect(cornerRadius: 11))
    }
}

struct PermissionsView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    let item: AppModel.Item
    @State private var granted: Set<SubappCapability> = []

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    toggle(.ai, "AI", "Use your connected AI provider. Requests may cost usage or credits.")
                    toggle(.notifications, "Notifications", "Show notifications and reminders, also while closed.")
                    toggle(.network, "Internet", "Load web content and call web services. Applies on the next launch.")
                } footer: {
                    Text("Imported apps start with every permission off.")
                }
            }
            .navigationTitle(item.metadata.name)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .onAppear { granted = model.grants.granted(item.id) }
        }
    }

    private func toggle(_ capability: SubappCapability, _ title: String, _ detail: String) -> some View {
        Toggle(isOn: Binding(get: { granted.contains(capability) }, set: { value in
            model.grants.set(item.id, capability, value)
            if capability == .notifications && !value { model.notifications.revoked(appId: item.id) }
            granted = model.grants.granted(item.id)
        })) {
            VStack(alignment: .leading) {
                Text(title)
                Text(detail).font(.caption).foregroundStyle(.secondary)
            }
        }
        .accessibilityIdentifier("permission_\(capability.rawValue)")
    }
}

struct ExportView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    let item: AppModel.Item
    @State private var name = ""
    @State private var files: [String] = []
    @State private var selected: Set<String> = []
    @State private var archive: URL?
    @State private var saving = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Package name") {
                    HStack { TextField("my-app", text: $name).textInputAutocapitalization(.never).autocorrectionDisabled(); Text(".zip").foregroundStyle(.secondary) }
                }
                Section {
                    if let archive {
                        ShareLink(item: archive) { Label("Share ZIP", systemImage: "square.and.arrow.up") }
                            .accessibilityIdentifier("package_btn_share_zip")
                    }
                    Button { saving = true } label: { Label("Save to Files", systemImage: "folder") }
                        .disabled(archive == nil)
                        .accessibilityIdentifier("package_btn_save_zip")
                }
                Section("Files (\(selected.count) of \(files.count))") {
                    ForEach(files, id: \.self) { file in
                        Button {
                            if selected.contains(file) { selected.remove(file) } else { selected.insert(file) }
                        } label: {
                            HStack { Text(file).foregroundStyle(.primary); Spacer(); if selected.contains(file) { Image(systemName: "checkmark") } }
                        }
                    }
                }
                if let error { Text(error).foregroundStyle(.red) }
            }
            .navigationTitle("Share & Package")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
            .fileExporter(isPresented: $saving, item: archive.map { ZipFile(url: $0) }, contentTypes: [.zip],
                          defaultFilename: "\(WorkspacePackage.sanitizePackageName(name)).zip") { _ in }
            .onAppear {
                name = WorkspacePackage.sanitizePackageName(item.metadata.name.lowercased().replacingOccurrences(of: " ", with: "_"))
                files = WorkspaceFiles.regularFiles(item.record.workspace).map(\.relativePath)
                selected = Set(files.filter { $0 != "app.log" })
                rebuild()
            }
            .onChange(of: selected) { _, _ in rebuild() }
            .onChange(of: name) { _, _ in rebuild() }
        }
    }

    private func rebuild() {
        do {
            archive = try model.exportZip(item.record, files: Array(selected), name: name)
            error = nil
        } catch {
            archive = nil
            self.error = "\(error)"
        }
    }
}

struct ZipFile: Transferable {
    let url: URL
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(exportedContentType: .zip) { SentTransferredFile($0.url) }
    }
}

struct SettingsView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var backup: URL?
    @State private var restoring = false
    @State private var saving = false
    @State private var history = 4

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button("Back up all subapps") {
                        do { backup = try model.backupAll(); saving = true } catch { model.notice = "\(error)" }
                    }
                    .accessibilityIdentifier("backup_all")
                    Button("Restore from backup") { restoring = true }
                        .accessibilityIdentifier("restore_backup")
                } header: { Text("Subapp backup") } footer: {
                    Text("One ZIP with every app's files and data, compatible with App² on Android. Restoring adds copies and never overwrites existing apps. Settings, permissions, reminders and AI credentials are not included.")
                }
                Section("Version history") {
                    Stepper("Keep \(history) snapshots", value: $history, in: 1...20)
                        .onChange(of: history) { _, value in model.settings.maxHistorySnapshots = value }
                }
                Section("Notifications") {
                    Button("Open notification settings") { _ = model.notifications.openSettings() }
                }
                AISettingsSection()
            }
            .navigationTitle("Settings")
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .onAppear { history = model.settings.maxHistorySnapshots }
            .fileExporter(isPresented: $saving, item: backup.map { ZipFile(url: $0) }, contentTypes: [.zip],
                          defaultFilename: backup?.lastPathComponent ?? "app2-subapps.zip") { _ in }
            .fileImporter(isPresented: $restoring, allowedContentTypes: [.zip]) { result in
                if case .success(let url) = result { model.restoreBackup(url) }
            }
        }
    }
}
