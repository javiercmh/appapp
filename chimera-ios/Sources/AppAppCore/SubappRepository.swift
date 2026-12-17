import Foundation

public struct SubappRecord: Equatable, Identifiable, Hashable, Sendable {
    public let id: String
    public let directory: URL
    var standalonePolicy: StandaloneWorkspace.Policy? = nil
    public var workspace: URL { directory.appendingPathComponent("workspace") }
    /// Native, non-portable per-app state (key-value store, reminders); never exported.
    public var nativeDirectory: URL { directory.appendingPathComponent("native") }
}

public struct SubappMetadata: Equatable {
    public var name: String
    public var shortName: String
    public var version: String
    public var main: String
    public var iconPath: String?
    public var description: String?

    /// Reads `manifest.json` leniently: a damaged manifest still shows a usable library row.
    public static func load(workspace: URL) -> SubappMetadata {
        let files = WorkspaceFiles(root: workspace)
        let object = (try? files.readText("manifest.json", maximum: 1 << 20)).flatMap(JSON.object) ?? [:]
        func text(_ key: String) -> String? {
            (object[key] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty
        }
        let name = text("name") ?? text("short_name") ?? "Untitled app"
        var icon: String?
        if let raw = text("icon") { icon = raw }
        if icon == nil, let icons = object["icons"] as? [[String: Any]], let src = icons.last?["src"] as? String { icon = src }
        if icon == nil, WorkspaceFiles.isRegularFile(workspace.appendingPathComponent("icon.png")) { icon = "icon.png" }
        return SubappMetadata(name: name, shortName: text("short_name") ?? name, version: text("version") ?? "",
                              main: text("main") ?? "index.html", iconPath: icon, description: text("description"))
    }
}

extension String {
    var nilIfEmpty: String? { isEmpty ? nil : self }
}

public enum LibraryState: Equatable {
    case loaded([String])
    case missing
    case unreadable(String)
}

/// The ordered identity list. An unreadable index must never become an empty replacement.
public struct LibraryIndex {
    public let file: URL

    public static func validId(_ id: String) -> Bool {
        guard let uuid = UUID(uuidString: id) else { return false }
        return uuid.uuidString.lowercased() == id
    }

    public func read() -> LibraryState {
        guard FileManager.default.fileExists(atPath: file.path) else { return .missing }
        guard let data = try? Data(contentsOf: file),
              let array = try? JSONSerialization.jsonObject(with: data) as? [Any] else { return .unreadable("Expected an app identity list") }
        var ids: [String] = []
        for value in array {
            guard let id = value as? String, Self.validId(id) else { return .unreadable("Invalid app identity") }
            ids.append(id)
        }
        guard Set(ids).count == ids.count else { return .unreadable("Duplicate app identities") }
        return .loaded(ids)
    }

    public func ids() throws -> [String] {
        switch read() {
        case .loaded(let ids): return ids
        case .missing:
            let siblings = (try? FileManager.default.contentsOfDirectory(atPath: file.deletingLastPathComponent().path)) ?? []
            if siblings.contains(where: Self.validId) {
                throw WorkspaceError.failed("The library index is missing. Recover the library before making changes.")
            }
            return []
        case .unreadable:
            throw WorkspaceError.failed("The library index could not be read. Recover the library before making changes.")
        }
    }

    public func write(_ ids: [String]) throws {
        _ = try self.ids()
        guard ids.allSatisfy(Self.validId), Set(ids).count == ids.count else { throw WorkspaceError.failed("Invalid identity list") }
        try WorkspaceFiles.atomicWrite(file, try JSONSerialization.data(withJSONObject: ids))
    }

    /// Deliberate recovery: keeps valid identities in stored order, appends discovered directories,
    /// and copies a damaged file aside first.
    public func recover(discovered: [String]) throws {
        var current: [String] = []
        switch read() {
        case .loaded(let ids): current = ids
        case .missing: break
        case .unreadable:
            let aside = file.deletingLastPathComponent().appendingPathComponent("index.damaged-\(Int64(Date().timeIntervalSince1970 * 1000)).json")
            try FileManager.default.copyItem(at: file, to: aside)
            let text = (try? String(contentsOf: file, encoding: .utf8)) ?? ""
            let pattern = try NSRegularExpression(pattern: "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
            current = pattern.matches(in: text, range: NSRange(text.startIndex..., in: text)).compactMap {
                Range($0.range, in: text).map { String(text[$0]) }
            }
        }
        var seen = Set<String>()
        let ids = (current + discovered.sorted()).filter { Self.validId($0) && seen.insert($0).inserted }
        try WorkspaceFiles.atomicWrite(file, try JSONSerialization.data(withJSONObject: ids))
    }
}

/// Owns stable app identities, the library index and new-app publication, like
/// `SubappRepository.kt`. Layout: `<root>/index.json` and `<root>/<uuid>/workspace/`.
public final class SubappRepository: @unchecked Sendable {
    public let root: URL
    public let starterTemplate: URL?
    private let operation = NSRecursiveLock()
    /// Called after an app's directory is gone so platform services can drop its state.
    public var onDeleted: ((String) -> Void)?

    public init(root: URL, starterTemplate: URL?) {
        self.root = root
        self.starterTemplate = starterTemplate
    }

    var index: LibraryIndex { LibraryIndex(file: root.appendingPathComponent("index.json")) }

    private func locked<T>(_ body: () throws -> T) rethrows -> T {
        operation.lock(); defer { operation.unlock() }
        return try body()
    }

    /// Creates the library on first launch, recovering interrupted publications.
    @discardableResult
    public func ensureInitialized(seedStarter: Bool = true) throws -> [SubappRecord] {
        try locked {
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try recoverPublication()
            if index.read() == .missing {
                try index.write([])
                if seedStarter, starterTemplate != nil { _ = try createStarter() }
            }
            return try list()
        }
    }

    public func list() throws -> [SubappRecord] {
        try locked {
            var seen = Set<String>()
            return try index.ids().filter { seen.insert($0).inserted }.compactMap(resolve)
        }
    }

    public func resolve(_ id: String) -> SubappRecord? {
        guard LibraryIndex.validId(id) else { return nil }
        let directory = root.appendingPathComponent(id)
        let record = SubappRecord(id: id, directory: directory)
        if WorkspaceFiles.isDirectory(directory), !WorkspaceOperations.shared.isBusy(record.workspace) {
            try? WorkspaceOperations.recover(record.workspace)
        }
        return WorkspaceFiles.isDirectory(record.workspace) || WorkspaceOperations.shared.isBusy(record.workspace) ? record : nil
    }

    public func reorder(_ ids: [String]) throws {
        try locked {
            let current = try list().map(\.id)
            guard ids.count == current.count, Set(ids) == Set(current) else {
                throw WorkspaceError.failed("App order must contain every installed app exactly once")
            }
            try index.write(ids)
        }
    }

    public func starterFiles() throws -> [String: Data] {
        guard let template = starterTemplate else { throw WorkspaceError.notFound("Starter template is not bundled") }
        var files: [String: Data] = [:]
        for entry in WorkspaceFiles.regularFiles(template) where !entry.relativePath.hasPrefix(".") {
            files[entry.relativePath] = try Data(contentsOf: entry.url)
        }
        guard files["index.html"] != nil else { throw WorkspaceError.notFound("Starter template has no index.html") }
        return files
    }

    public func createStarter() throws -> SubappRecord {
        let files = try starterFiles()
        return try publishNewApp(label: "Starter Template") { workspace in
            let target = WorkspaceFiles(root: workspace)
            for (name, data) in files { try target.writeBytes(name, data) }
        }
    }

    /// Copies a validated source workspace into a new app with a new identity (no grants).
    public func createImported(from source: URL, provenance: String? = nil) throws -> SubappRecord {
        guard WorkspaceFiles.isRegularFile(source.appendingPathComponent("index.html")) else {
            throw WorkspaceError.failed("Imported app must contain index.html")
        }
        return try publishNewApp(label: "Imported App", provenance: provenance) { workspace in
            try WorkspaceFiles.copyTree(from: source, to: workspace)
            guard Self.sameFiles(source, workspace) else { throw WorkspaceError.failed("Imported app copy could not be verified") }
        }
    }

    /// Extracts a ZIP to private staging, then publishes it as a new app.
    public func importZip(_ archive: URL, temporaryDirectory: URL = FileManager.default.temporaryDirectory,
                          isCancelled: () -> Bool = { false }) throws -> SubappRecord {
        let staged = temporaryDirectory.appendingPathComponent("zip-app-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: staged) }
        let imported = try WorkspacePackage.extract(archive: archive, to: staged, isCancelled: isCancelled)
        guard !imported.isEmpty else { throw WorkspaceError.failed("The selected ZIP file contains no readable project files.") }
        if isCancelled() { throw CancellationError() }
        return try createImported(from: staged)
    }

    var journal: URL { root.appendingPathComponent("publication-journal.json") }

    /// Builds the app in staging, journals it, renames it into place, then registers it; an
    /// interruption before registration is rolled back at the next start.
    private func publishNewApp(label: String, provenance: String? = nil, build: (URL) throws -> Void) throws -> SubappRecord {
        try locked {
            _ = try index.ids()
            try recoverPublication()
            let id = UUID().uuidString.lowercased()
            let staging = root.appendingPathComponent("\(id).staging")
            defer { try? FileManager.default.removeItem(at: staging) }
            let workspace = staging.appendingPathComponent("workspace")
            try FileManager.default.createDirectory(at: workspace, withIntermediateDirectories: true)
            try build(workspace)
            guard WorkspaceHistory(appDirectory: staging).captureInitialVersion(label: label) else {
                throw WorkspaceError.failed("Could not save initial version")
            }
            if let provenance { try WorkspaceFiles.atomicWrite(staging.appendingPathComponent("import-source.json"), Data(provenance.utf8)) }
            try WorkspaceFiles.atomicWrite(journal, try JSONSerialization.data(withJSONObject: [id]))
            let final = root.appendingPathComponent(id)
            try FileManager.default.moveItem(at: staging, to: final)
            try index.write(try index.ids() + [id])
            try? FileManager.default.removeItem(at: journal)
            return SubappRecord(id: id, directory: final)
        }
    }

    private func recoverPublication() throws {
        let fm = FileManager.default
        if let data = try? Data(contentsOf: journal), let ids = try? JSONSerialization.jsonObject(with: data) as? [String] {
            let registered = Set((try? index.ids()) ?? [])
            for id in ids where LibraryIndex.validId(id) && !registered.contains(id) {
                try? fm.removeItem(at: root.appendingPathComponent(id))
            }
            try? fm.removeItem(at: journal)
        }
        for name in (try? fm.contentsOfDirectory(atPath: root.path)) ?? [] where name.hasSuffix(".staging") {
            try? fm.removeItem(at: root.appendingPathComponent(name))
        }
    }

    public func recoverLibrary() throws -> [SubappRecord] {
        try locked {
            let names = (try? FileManager.default.contentsOfDirectory(atPath: root.path)) ?? []
            let discovered = names.filter {
                LibraryIndex.validId($0) && WorkspaceFiles.isDirectory(root.appendingPathComponent($0).appendingPathComponent("workspace"))
            }
            try index.recover(discovered: discovered)
            return try list()
        }
    }

    /// Deletes the app first; only a completed deletion clears its native state.
    @discardableResult
    public func delete(_ id: String) throws -> Bool {
        try locked {
            guard let record = resolve(id) else { return false }
            _ = try index.ids()
            try WorkspaceOperations.shared.run(record.workspace, replacement: true) {
                try FileManager.default.removeItem(at: record.directory)
            }
            try index.write(try index.ids().filter { $0 != id })
            onDeleted?(id)
            return true
        }
    }

    public static func sameFiles(_ a: URL, _ b: URL) -> Bool {
        let left = WorkspaceFiles.regularFiles(a), right = WorkspaceFiles.regularFiles(b)
        guard left.map(\.relativePath) == right.map(\.relativePath) else { return false }
        for (l, r) in zip(left, right) where (try? Data(contentsOf: l.url)) != (try? Data(contentsOf: r.url)) { return false }
        return true
    }
}
