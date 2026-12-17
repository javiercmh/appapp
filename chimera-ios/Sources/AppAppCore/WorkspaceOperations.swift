import Foundation

/// Workspace reservation, document generation, staged replacement and interruption recovery.
/// Mirrors `WorkspaceOperations.kt`: while a reservation is held, bridge calls fail fast and the
/// asset server answers 503; a *replacement* advances the generation so earlier pages can no
/// longer write and must reload.
public final class WorkspaceOperations: @unchecked Sendable {
    public static let shared = WorkspaceOperations()

    private let state = NSLock()
    private var owners: [String: UUID] = [:]
    private var versions: [String: Int64] = [:]
    private var locks: [String: NSRecursiveLock] = [:]

    public struct Busy: Error, CustomStringConvertible {
        public var description: String { "A workspace operation is in progress" }
    }

    static func key(_ root: URL) -> String { root.standardizedFileURL.resolvingSymlinksInPath().path }

    /// The per-workspace monitor used for every mutation (bridge, editor, history, log).
    public func lock(for root: URL) -> NSRecursiveLock {
        state.lock(); defer { state.unlock() }
        let k = Self.key(root)
        if let existing = locks[k] { return existing }
        let created = NSRecursiveLock()
        locks[k] = created
        return created
    }

    public func withLock<T>(_ root: URL, _ body: () throws -> T) rethrows -> T {
        let monitor = lock(for: root)
        monitor.lock(); defer { monitor.unlock() }
        return try body()
    }

    public func version(_ root: URL) -> Int64 {
        state.lock(); defer { state.unlock() }
        return versions[Self.key(root)] ?? 0
    }

    public func isBusy(_ root: URL) -> Bool {
        state.lock(); defer { state.unlock() }
        return owners[Self.key(root)] != nil
    }

    /// Reserves the workspace and runs `operation` under its lock.
    public func run<T>(_ root: URL, replacement: Bool = true, _ operation: () throws -> T) throws -> T {
        let k = Self.key(root)
        let lease = UUID()
        state.lock()
        if owners[k] != nil { state.unlock(); throw Busy() }
        owners[k] = lease
        if replacement { versions[k, default: 0] += 1 }
        state.unlock()
        defer {
            state.lock()
            if owners[k] == lease { owners[k] = nil }
            state.unlock()
        }
        return try withLock(root, operation)
    }

    static func staging(_ root: URL) -> URL { root.deletingLastPathComponent().appendingPathComponent("workspace_import_staging") }
    static func previous(_ root: URL) -> URL { root.deletingLastPathComponent().appendingPathComponent("workspace_import_old") }

    /// Fully prepares the new tree before the two-rename activation; the old tree is recoverable.
    public static func replace(_ root: URL, prepare: (URL) throws -> Void) throws {
        let fm = FileManager.default
        try recover(root)
        let staged = staging(root), old = previous(root)
        defer { try? fm.removeItem(at: staged) }
        try fm.createDirectory(at: staged, withIntermediateDirectories: true)
        try prepare(staged)
        guard WorkspaceFiles.isRegularFile(staged.appendingPathComponent("index.html")) else {
            throw WorkspaceError.failed("Workspace must contain index.html at its root")
        }
        if fm.fileExists(atPath: root.path) { try fm.moveItem(at: root, to: old) }
        do { try fm.moveItem(at: staged, to: root) } catch {
            if fm.fileExists(atPath: old.path), !fm.fileExists(atPath: root.path) { try fm.moveItem(at: old, to: root) }
            throw error
        }
        try? fm.removeItem(at: old)
    }

    public struct TextRestore { public let keptUnreadable: [String]; public let ignoredEntries: [String] }

    /// Replaces known text files with `snapshot`; binary, unknown and non-UTF-8 files stay untouched.
    public static func restoreText(_ root: URL, snapshot: [String: String]) throws -> TextRestore {
        var kept: [String] = [], ignored: [String] = []
        try replace(root) { staged in
            try WorkspaceFiles.copyTree(from: root, to: staged)
            let files = WorkspaceFiles(root: staged)
            for entry in WorkspaceFiles.regularFiles(staged) {
                let name = entry.relativePath
                guard WorkspaceFiles.isHistoryText(name) else { continue }
                let bytes = try Data(contentsOf: entry.url)
                if WorkspaceFiles.normalize(name) != name || WorkspaceFiles.decodeUTF8(bytes) == nil {
                    kept.append(name); continue
                }
                if snapshot[name] == nil { try FileManager.default.removeItem(at: entry.url) }
            }
            for (name, text) in snapshot.sorted(by: { $0.key < $1.key }) {
                guard WorkspaceFiles.normalize(name) == name else { throw WorkspaceError.invalidPath("Invalid snapshot path") }
                if !WorkspaceFiles.isHistoryText(name) { ignored.append(name) } else if !kept.contains(name) { try files.writeText(name, text) }
            }
        }
        return TextRestore(keptUnreadable: kept, ignoredEntries: ignored)
    }

    public static func recover(_ root: URL) throws {
        let fm = FileManager.default
        let old = previous(root)
        if fm.fileExists(atPath: old.path), !fm.fileExists(atPath: root.path) { try fm.moveItem(at: old, to: root) }
        if fm.fileExists(atPath: old.path) { try fm.removeItem(at: old) }
        if fm.fileExists(atPath: staging(root).path) { try fm.removeItem(at: staging(root)) }
        guard let enumerator = fm.enumerator(at: root, includingPropertiesForKeys: nil) else { return }
        for case let url as URL in enumerator where url.lastPathComponent.hasPrefix(WorkspaceFiles.temporaryPrefix) {
            try? fm.removeItem(at: url)
        }
    }
}
