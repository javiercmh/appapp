import AppAppCore
import AppAppRuntime
import SwiftUI
import UIKit

/// The editor hub (`</>`): browse, edit, create and delete workspace files, run with a snapshot,
/// and restore earlier versions. Bound to one subapp ID, like Android's MainActivity.
struct EditorView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    let record: SubappRecord
    @State private var files: [WorkspaceFiles.Entry] = []
    @State private var editing: String?
    @State private var running = false
    @State private var showHistory = false
    @State private var newName = ""
    @State private var creating = false
    @State private var message: String?

    static let protected: Set<String> = ["index.html", "manifest.json"]

    var body: some View {
        NavigationStack {
            List {
                ForEach(files, id: \.relativePath) { file in
                    Button { editing = file.relativePath } label: {
                        HStack {
                            Image(systemName: WorkspaceFiles.isHistoryText(file.relativePath) || file.relativePath.hasSuffix(".log") ? "doc.text" : "doc")
                            Text(file.relativePath).foregroundStyle(.primary)
                            Spacer()
                            Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file)).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityIdentifier("editor_file")
                    .swipeActions {
                        if !Self.protected.contains(file.relativePath) {
                            Button(role: .destructive) { delete(file.relativePath) } label: { Label("Delete", systemImage: "trash") }
                        }
                    }
                }
            }
            .navigationTitle(SubappMetadata.load(workspace: record.workspace).name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } }
                ToolbarItemGroup(placement: .primaryAction) {
                    Button { creating = true } label: { Image(systemName: "doc.badge.plus") }.accessibilityIdentifier("editor_new_file")
                    Button { showHistory = true } label: { Image(systemName: "clock.arrow.circlepath") }.accessibilityIdentifier("editor_history")
                    Button { run() } label: { Image(systemName: "play.fill") }.accessibilityIdentifier("editor_run")
                }
            }
            .refreshable { reload() }
            .onAppear(perform: reload)
            .alert("New file", isPresented: $creating) {
                TextField("js/feature.js", text: $newName).textInputAutocapitalization(.never).autocorrectionDisabled()
                Button("Create") { create() }
                Button("Cancel", role: .cancel) {}
            }
            .alert(message ?? "", isPresented: Binding(get: { message != nil }, set: { if !$0 { message = nil } })) { Button("OK", role: .cancel) {} }
            .sheet(item: Binding(get: { editing.map(EditingFile.init) }, set: { editing = $0?.path })) { file in
                FileEditor(record: record, path: file.path) { reload() }
            }
            .sheet(isPresented: $showHistory) { HistoryView(record: record) { reload() } }
            .fullScreenCover(isPresented: $running) { RuntimeScreen(record: record) }
        }
    }

    struct EditingFile: Identifiable { let path: String; var id: String { path } }

    private func reload() { files = WorkspaceFiles.regularFiles(record.workspace) }

    private var history: WorkspaceHistory {
        WorkspaceHistory(appDirectory: record.directory, maxSnapshots: model.settings.maxHistorySnapshots)
    }

    /// A snapshot is taken before every Run, as on Android.
    private func run() {
        _ = history.saveSnapshot(label: "Run Snapshot")
        running = true
    }

    private func create() {
        let name = newName
        newName = ""
        do {
            try WorkspaceOperations.shared.run(record.workspace, replacement: false) {
                let url = try WorkspaceFiles(root: record.workspace).url(name)
                guard !FileManager.default.fileExists(atPath: url.path) else { throw WorkspaceError.failed("File already exists") }
                try WorkspaceFiles(root: record.workspace).writeText(name, "")
            }
            reload()
            editing = WorkspaceFiles.normalize(name)
        } catch { message = "\(error)" }
    }

    private func delete(_ path: String) {
        guard history.saveSnapshot(label: "Before deleting \(path)") != nil || !WorkspaceFiles.isHistoryText(path) else {
            message = "Could not save a version before deleting."
            return
        }
        do {
            try WorkspaceOperations.shared.run(record.workspace, replacement: false) {
                try FileManager.default.removeItem(at: try WorkspaceFiles(root: record.workspace).url(path))
            }
        } catch { message = "\(error)" }
        reload()
    }
}

struct FileEditor: View {
    @Environment(\.dismiss) private var dismiss
    let record: SubappRecord
    let path: String
    let onSaved: () -> Void
    @State private var text = ""
    @State private var original = ""
    @State private var readable = true
    @State private var confirmDiscard = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Group {
                if readable {
                    CodeTextView(text: $text, language: CodeLanguage(path: path))
                } else {
                    ContentUnavailableView("Binary file", systemImage: "doc", description: Text("This file is not UTF-8 text and cannot be edited here."))
                }
            }
            .navigationTitle(path)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { if text != original { confirmDiscard = true } else { dismiss() } }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save() }.disabled(!readable || text == original).accessibilityIdentifier("editor_save")
                }
            }
            .confirmationDialog("Discard unsaved changes?", isPresented: $confirmDiscard, titleVisibility: .visible) {
                Button("Discard", role: .destructive) { dismiss() }
            }
            .alert(error ?? "", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } })) { Button("OK", role: .cancel) {} }
            .onAppear(perform: load)
            .interactiveDismissDisabled(text != original)
        }
    }

    private func load() {
        do {
            let loaded = try WorkspaceFiles(root: record.workspace).readText(path, maximum: BridgeFileLimits.maxTextBytes)
            text = loaded
            original = loaded
        } catch { readable = false }
    }

    private func save() {
        do {
            try WorkspaceOperations.shared.run(record.workspace, replacement: false) {
                try WorkspaceFiles(root: record.workspace).writeText(path, text)
            }
            original = text
            onSaved()
        } catch { self.error = "\(error)" }
    }
}

struct HistoryView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    let record: SubappRecord
    let onRestored: () -> Void
    @State private var snapshots: [WorkspaceSnapshot] = []
    @State private var confirm: WorkspaceSnapshot?
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List(snapshots) { snapshot in
                Button { confirm = snapshot } label: {
                    VStack(alignment: .leading) {
                        Text(snapshot.label).foregroundStyle(.primary)
                        Text("\(snapshot.formattedTime) · \(snapshot.fileCount) files").font(.caption).foregroundStyle(.secondary)
                    }
                }
                .accessibilityIdentifier("history_snapshot")
            }
            .overlay { if snapshots.isEmpty { ContentUnavailableView("No versions yet", systemImage: "clock") } }
            .navigationTitle("Version history")
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .confirmationDialog("Restore this version?", isPresented: Binding(get: { confirm != nil }, set: { if !$0 { confirm = nil } }),
                                titleVisibility: .visible, presenting: confirm) { snapshot in
                Button("Restore") { restore(snapshot) }
            } message: { _ in
                Text("Text files return to this version. The current version is saved first. Images and other binary files are not changed.")
            }
            .alert(error ?? "", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } })) { Button("OK", role: .cancel) {} }
            .onAppear(perform: load)
        }
    }

    private var history: WorkspaceHistory {
        WorkspaceHistory(appDirectory: record.directory, maxSnapshots: model.settings.maxHistorySnapshots)
    }

    private func load() { snapshots = (try? history.snapshots()) ?? [] }

    private func restore(_ snapshot: WorkspaceSnapshot) {
        do {
            try history.restore(snapshotId: snapshot.id)
            onRestored()
            dismiss()
        } catch { self.error = "\(error)" }
    }
}

enum CodeLanguage {
    case html, css, javascript, json, plain

    init(path: String) {
        switch (path as NSString).pathExtension.lowercased() {
        case "html", "htm", "svg", "xml": self = .html
        case "css": self = .css
        case "js", "mjs", "ts": self = .javascript
        case "json": self = .json
        default: self = .plain
        }
    }
}

/// UITextView with regex syntax highlighting (like Android's SyntaxHighlighter) and the system
/// find-and-replace bar (Android's SearchHelper).
struct CodeTextView: UIViewRepresentable {
    @Binding var text: String
    let language: CodeLanguage

    func makeUIView(context: Context) -> UITextView {
        let view = UITextView()
        view.font = .monospacedSystemFont(ofSize: 13, weight: .regular)
        view.autocapitalizationType = .none
        view.autocorrectionType = .no
        view.smartQuotesType = .no
        view.smartDashesType = .no
        view.spellCheckingType = .no
        view.isFindInteractionEnabled = true
        view.delegate = context.coordinator
        view.alwaysBounceVertical = true
        view.keyboardDismissMode = .interactive
        view.accessibilityIdentifier = "editor_text"
        view.text = text
        Highlighter.apply(to: view.textStorage, language: language)
        return view
    }

    func updateUIView(_ view: UITextView, context: Context) {
        if view.text != text {
            view.text = text
            Highlighter.apply(to: view.textStorage, language: language)
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    final class Coordinator: NSObject, UITextViewDelegate {
        let parent: CodeTextView
        init(_ parent: CodeTextView) { self.parent = parent }
        func textViewDidChange(_ view: UITextView) {
            parent.text = view.text
            let selection = view.selectedRange
            Highlighter.apply(to: view.textStorage, language: parent.language)
            view.selectedRange = selection
        }
    }
}

enum Highlighter {
    static let rules: [CodeLanguage: [(String, UIColor)]] = [
        .html: [("</?[A-Za-z][A-Za-z0-9-]*", .systemPink), ("\\s[A-Za-z-:]+(?==)", .systemOrange), ("\"[^\"]*\"|'[^']*'", .systemGreen), ("<!--[\\s\\S]*?-->", .systemGray)],
        .css: [("[.#]?[A-Za-z_-][A-Za-z0-9_-]*(?=\\s*\\{)", .systemPink), ("[A-Za-z-]+(?=\\s*:)", .systemTeal), ("\"[^\"]*\"|'[^']*'", .systemGreen), ("/\\*[\\s\\S]*?\\*/", .systemGray)],
        .javascript: [("\\b(const|let|var|function|return|if|else|for|while|import|export|from|async|await|new|class|try|catch|throw|of|in)\\b", .systemPink),
                      ("\\b\\d+(\\.\\d+)?\\b", .systemPurple), ("\"(\\\\.|[^\"\\\\])*\"|'(\\\\.|[^'\\\\])*'|`[^`]*`", .systemGreen), ("//[^\\n]*|/\\*[\\s\\S]*?\\*/", .systemGray)],
        .json: [("\"(\\\\.|[^\"\\\\])*\"(?=\\s*:)", .systemTeal), (":\\s*\"(\\\\.|[^\"\\\\])*\"", .systemGreen), ("\\b(true|false|null|-?\\d+(\\.\\d+)?)\\b", .systemPurple)],
    ]

    static func apply(to storage: NSTextStorage, language: CodeLanguage) {
        let range = NSRange(location: 0, length: storage.length)
        storage.beginEditing()
        storage.setAttributes([.font: UIFont.monospacedSystemFont(ofSize: 13, weight: .regular), .foregroundColor: UIColor.label], range: range)
        // Highlighting very large files would make typing sluggish.
        if storage.length < 300_000 {
            for (pattern, color) in rules[language] ?? [] {
                guard let regex = try? NSRegularExpression(pattern: pattern) else { continue }
                regex.enumerateMatches(in: storage.string, range: range) { match, _, _ in
                    if let match { storage.addAttribute(.foregroundColor, value: color, range: match.range) }
                }
            }
        }
        storage.endEditing()
    }
}
