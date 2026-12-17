import AppAppCore
import SwiftUI
import UniformTypeIdentifiers

private struct BackupDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }
    let bytes: Data
    init(_ data: Data) { bytes = data }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        bytes = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

struct StandaloneBackupSection: View {
    let record: SubappRecord
    let onRestore: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var document: BackupDocument?
    @State private var exporting = false
    @State private var importing = false
    @State private var pending: Data?
    @State private var errorText: String?
    @State private var busy = false

    var body: some View {
        Section {
            Button("Export data") {
                perform {
                    let app = record
                    let data = try await Task.detached { try StandaloneWorkspace.backup(app) }.value
                    document = BackupDocument(data)
                    exporting = true
                }
            }
            Button("Restore data") { importing = true }
            if let space = try? record.workspace.resourceValues(forKeys: [.volumeAvailableCapacityKey]).volumeAvailableCapacity {
                LabeledContent("Available on device", value: ByteCountFormatter.string(fromByteCount: Int64(space), countStyle: .file))
            }
            if busy { ProgressView() }
        } header: {
            Text("Data backup")
        } footer: {
            Text("Includes the app’s JSON data, which may contain personal information. Excludes media, API keys and device permissions. Keep the file private.")
        }
        .disabled(busy)
        .fileExporter(isPresented: $exporting, document: document, contentType: .json, defaultFilename: "Backup.json") {
            if case .failure(let error) = $0 { errorText = error.localizedDescription }
            document = nil
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.json]) { result in
            perform {
                let url = try result.get()
                pending = try await Task.detached {
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    let file = try FileHandle(forReadingFrom: url)
                    defer { try? file.close() }
                    guard let data = try file.read(upToCount: StandaloneWorkspace.maxBackupBytes + 1),
                          data.count <= StandaloneWorkspace.maxBackupBytes else { throw CocoaError(.fileReadCorruptFile) }
                    return data
                }.value
            }
        }
        .confirmationDialog("Replace saved data with this backup?", isPresented: Binding(
            get: { pending != nil }, set: { if !$0 { pending = nil } }
        ), titleVisibility: .visible, presenting: pending) { data in
            Button("Replace data", role: .destructive) {
                perform {
                    let app = record
                    try await Task.detached { try StandaloneWorkspace.restore(data, to: app) }.value
                    onRestore()
                    dismiss()
                }
            }
        } message: { _ in
            Text("This overwrites matching files and reloads the app. Export a copy first and finish any generation in progress.")
        }
        .alert("Backup failed", isPresented: Binding(get: { errorText != nil }, set: { if !$0 { errorText = nil } })) {
            Button("OK") { errorText = nil }
        } message: { Text(errorText ?? "") }
    }

    private func perform(_ operation: @escaping @MainActor () async throws -> Void) {
        busy = true
        Task { @MainActor in
            defer { busy = false }
            do { try await operation() }
            catch { errorText = String(describing: error) }
        }
    }
}
