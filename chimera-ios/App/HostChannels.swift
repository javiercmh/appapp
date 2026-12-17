import AppAppCore
import AppAppRuntime
import SwiftUI
import Translation
import UIKit
import UniformTypeIdentifiers

enum HostChannels {
    @MainActor
    static func make(for record: SubappRecord, model: AppModel, presenter: UIViewController, aiAvailable: Bool) -> [RuntimeChannel] {
        var channels: [RuntimeChannel] = [ShareChannel(record: record, presenter: presenter),
         SaveChannel(record: record, presenter: presenter),
         TranslationChannel(presenter: presenter),
         SpeechChannel(),
         TextRecognitionChannel()]
        if aiAvailable { channels.append(AIChannel(record: record, model: model, presenter: presenter)) }
        return channels
    }
}

/// Foreground and reservation guards shared by Share and Save (Android's ChannelProcessor rules).
@MainActor
func guardForeground(_ record: SubappRecord, presenter: UIViewController?) throws {
    guard UIApplication.shared.applicationState == .active, presenter?.view.window != nil else {
        throw ChannelError("not_foreground", "Open the app to use this.")
    }
    if WorkspaceOperations.shared.isBusy(record.workspace) {
        throw ChannelError("busy", "The app is busy with another operation. Try again in a moment.")
    }
}

/// `window.AppShare`: the iOS share sheet for text or a UTF-8 text file. Resolves when the sheet
/// is shown; that does not confirm delivery.
@MainActor
final class ShareChannel: RuntimeChannel, ClosableChannel {
    let name = "AppShare"
    let record: SubappRecord
    weak var presenter: UIViewController?
    private var open = false
    static let types = ["text/plain": "txt", "application/json": "json", "text/markdown": "md", "text/csv": "csv"]
    static let directory = FileManager.default.temporaryDirectory.appendingPathComponent("shares", isDirectory: true)

    init(record: SubappRecord, presenter: UIViewController) {
        self.record = record
        self.presenter = presenter
    }

    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard let parsed = ChannelMessages.parse(message, maxBytes: 64 * 1024 * 1024) else { return }
        guard case .success(let request) = parsed else { return }
        do {
            try guardForeground(record, presenter: presenter)
            switch request.action {
            case "availability":
                reply(ChannelMessages.value(request.id, ["available": true, "file": true]))
            case "text":
                guard let text = request.options["text"] as? String, !text.isEmpty, text.utf16.count <= 100_000 else {
                    throw ChannelError("invalid_arguments", "Text must be 1 to 100,000 characters.")
                }
                if let title = request.options["title"], !((title as? String).map { $0.utf16.count <= 200 } ?? false) {
                    throw ChannelError("invalid_arguments", "Title must be text of at most 200 characters.")
                }
                try present([text], id: request.id, reply: reply)
            case "file":
                guard let mime = request.options["mimeType"] as? String, let ext = Self.types[mime] else {
                    throw ChannelError("invalid_arguments", "Unsupported file type.")
                }
                guard let content = request.options["content"] as? String, let rawName = request.options["name"] as? String else {
                    throw ChannelError("invalid_arguments", "A name and text content are required.")
                }
                let bytes = Data(content.utf8)
                guard bytes.count <= 10 * 1024 * 1024 else { throw ChannelError("too_large", "The file is larger than 10 MiB.") }
                Self.sweep()
                let folder = Self.directory.appendingPathComponent(UUID().uuidString, isDirectory: true)
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let file = folder.appendingPathComponent(ChannelMessages.forcingExtension(ChannelMessages.safeName(rawName, fallback: "shared"), ext))
                try bytes.write(to: file)
                try present([file], id: request.id, reply: reply)
            default:
                throw ChannelError("invalid_arguments", "Unsupported share command.")
            }
        } catch let error as ChannelError {
            reply(ChannelMessages.error(request.id, error))
        } catch {
            reply(ChannelMessages.error(request.id, ChannelError("failed", "Sharing failed.")))
        }
    }

    private func present(_ items: [Any], id: String, reply: @escaping (String) -> Void) throws {
        guard !open, let presenter else { throw ChannelError("busy", "A share sheet is already open.") }
        let sheet = UIActivityViewController(activityItems: items, applicationActivities: nil)
        sheet.popoverPresentationController?.sourceView = presenter.view
        sheet.popoverPresentationController?.sourceRect = CGRect(x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 1, height: 1)
        sheet.completionWithItemsHandler = { [weak self] _, _, _, _ in self?.open = false }
        open = true
        presenter.present(sheet, animated: true) { reply(ChannelMessages.value(id, ["launched": true])) }
    }

    /// Shared files stay available after the sheet closes and are removed after 24 hours.
    static func sweep() {
        let limit = Date().addingTimeInterval(-24 * 3600)
        for folder in (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.creationDateKey])) ?? [] {
            if let created = try? folder.resourceValues(forKeys: [.creationDateKey]).creationDate, created < limit {
                try? FileManager.default.removeItem(at: folder)
            }
        }
    }

    func close() {}
}

/// `window.AppSave`: Save as through the Files export picker. Bytes are snapshotted before the
/// picker opens; `saved` is reported only after the picker finished the copy.
@MainActor
final class SaveChannel: NSObject, RuntimeChannel, ClosableChannel, UIDocumentPickerDelegate {
    let name = "AppSave"
    let record: SubappRecord
    weak var presenter: UIViewController?
    private var pending: (id: String, reply: (String) -> Void, staged: URL, page: Int)?
    static let textTypes = ["text/plain": "txt", "application/json": "json", "text/markdown": "md", "text/csv": "csv", "text/html": "html"]
    static let directory = FileManager.default.temporaryDirectory.appendingPathComponent("saveas", isDirectory: true)

    init(record: SubappRecord, presenter: UIViewController) {
        self.record = record
        self.presenter = presenter
    }

    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard let parsed = ChannelMessages.parse(message, maxBytes: 64 * 1024 * 1024) else { return }
        guard case .success(let request) = parsed else { return }
        do {
            try guardForeground(record, presenter: presenter)
            switch request.action {
            case "availability":
                reply(ChannelMessages.value(request.id, ["available": true, "file": true]))
            case "text":
                guard let mime = request.options["mimeType"] as? String, let ext = Self.textTypes[mime] else {
                    throw ChannelError("invalid_arguments", "Unsupported file type.")
                }
                guard let content = request.options["content"] as? String, let rawName = request.options["name"] as? String else {
                    throw ChannelError("invalid_arguments", "A name and text content are required.")
                }
                let bytes = Data(content.utf8)
                guard bytes.count <= 10 * 1024 * 1024 else { throw ChannelError("too_large", "The text is larger than 10 MiB.") }
                try open(bytes, name: ChannelMessages.forcingExtension(ChannelMessages.safeName(rawName, fallback: "export"), ext),
                         id: request.id, page: session.page, reply: reply)
            case "file":
                guard let path = request.options["path"] as? String else { throw ChannelError("invalid_arguments", "A workspace path is required.") }
                if let name = request.options["name"], !(name is String) { throw ChannelError("invalid_arguments", "Name must be text.") }
                // Snapshot under the workspace lock, refusing a stale page.
                let bytes: Data = try WorkspaceOperations.shared.withLock(record.workspace) {
                    guard case .valid(_, let url) = WorkspaceFiles.resolve(root: record.workspace, rawPath: path) else {
                        throw ChannelError("invalid_arguments", "Invalid workspace path.")
                    }
                    guard WorkspaceFiles.isRegularFile(url) else { throw ChannelError("not_found", "The file does not exist.") }
                    guard WorkspaceFiles.fileSize(url) <= 64 * 1024 * 1024 else { throw ChannelError("too_large", "The file is larger than 64 MiB.") }
                    return try Data(contentsOf: url)
                }
                let fallback = (path as NSString).lastPathComponent
                let name = ChannelMessages.safeName(request.options["name"] as? String ?? fallback, fallback: "file")
                try open(bytes, name: name, id: request.id, page: session.page, reply: reply)
            default:
                throw ChannelError("invalid_arguments", "Unsupported save command.")
            }
        } catch let error as ChannelError {
            reply(ChannelMessages.error(request.id, error))
        } catch {
            reply(ChannelMessages.error(request.id, ChannelError("failed", "Save failed.")))
        }
    }

    private func open(_ bytes: Data, name: String, id: String, page: Int, reply: @escaping (String) -> Void) throws {
        guard pending == nil, let presenter else { throw ChannelError("busy", "A save picker is already open.") }
        let folder = Self.directory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let staged = folder.appendingPathComponent(name)
        try bytes.write(to: staged)
        let picker = UIDocumentPickerViewController(forExporting: [staged], asCopy: true)
        picker.delegate = self
        pending = (id, reply, staged, page)
        presenter.present(picker, animated: true)
    }

    private func finish(_ value: Any) {
        guard let current = pending else { return }
        pending = nil
        try? FileManager.default.removeItem(at: current.staged.deletingLastPathComponent())
        current.reply(ChannelMessages.value(current.id, value))
    }

    nonisolated func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        Task { @MainActor in self.finish(["saved": true, "name": urls.first?.lastPathComponent ?? ""]) }
    }

    nonisolated func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        Task { @MainActor in self.finish(["saved": false, "cancelled": true]) }
    }

    func close() {
        if let current = pending { try? FileManager.default.removeItem(at: current.staged.deletingLastPathComponent()) }
        pending = nil
    }
}

/// `window.AppTranslation`: opens Apple's system translation sheet (iOS 17.4+) with the text. Like
/// Android's ACTION_TRANSLATE, no translated text comes back to the page.
@MainActor
final class TranslationChannel: RuntimeChannel {
    let name = "AppTranslation"
    weak var presenter: UIViewController?

    init(presenter: UIViewController) { self.presenter = presenter }

    static var supported: Bool {
        if #available(iOS 17.4, *) { return true }
        return false
    }

    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard let parsed = ChannelMessages.parse(message, maxBytes: 1024 * 1024), case .success(let request) = parsed else { return }
        switch request.action {
        case "availability":
            reply(ChannelMessages.value(request.id, ["available": Self.supported && UIApplication.shared.applicationState == .active]))
        case "open":
            guard let text = request.options["text"] as? String, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  text.utf16.count <= 100_000 else {
                reply(ChannelMessages.error(request.id, ChannelError("invalid_request", "Text must be 1 to 100,000 characters.")))
                return
            }
            guard #available(iOS 17.4, *), let presenter, UIApplication.shared.applicationState == .active else {
                reply(ChannelMessages.error(request.id, ChannelError("unavailable", "Translation is not available on this device.")))
                return
            }
            let host = UIHostingController(rootView: TranslationHost(text: text) { [weak presenter] in presenter?.dismiss(animated: false) })
            host.view.backgroundColor = .clear
            host.modalPresentationStyle = .overFullScreen
            presenter.present(host, animated: false) { reply(ChannelMessages.value(request.id, ["opened": true])) }
        default:
            reply(ChannelMessages.error(request.id, ChannelError("invalid_request", "Unsupported translation command.")))
        }
    }
}

@available(iOS 17.4, *)
private struct TranslationHost: View {
    let text: String
    let onClose: () -> Void
    @State private var shown = false

    var body: some View {
        Color.clear
            .translationPresentation(isPresented: $shown, text: text)
            .onAppear { shown = true }
            .onChange(of: shown) { _, visible in if !visible { onClose() } }
    }
}
