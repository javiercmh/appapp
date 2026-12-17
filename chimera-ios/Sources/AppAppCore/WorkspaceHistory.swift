import Foundation

public struct WorkspaceSnapshot: Equatable, Identifiable {
    public let id: String
    public let timestamp: Int64
    public let formattedTime: String
    public let label: String
    public let files: [String: String]
    public var fileCount: Int { files.count }
}

/// Text snapshots in the same JSON shape as Android (`workspace_history.json` plus
/// `workspace_initial_snapshot.json` beside the workspace): newest first, bounded retention, one
/// permanent initial version. Only known UTF-8 text formats are captured or restored.
public final class WorkspaceHistory {
    public static let initialSnapshotId = "initial_subapp_snapshot"
    public let appDirectory: URL
    public var maxSnapshots: Int
    private let log: (String) -> Void

    var historyFile: URL { appDirectory.appendingPathComponent("workspace_history.json") }
    var initialFile: URL { appDirectory.appendingPathComponent("workspace_initial_snapshot.json") }
    public var workspace: URL { appDirectory.appendingPathComponent("workspace") }

    public init(appDirectory: URL, maxSnapshots: Int = 4, log: @escaping (String) -> Void = { _ in }) {
        self.appDirectory = appDirectory
        self.maxSnapshots = maxSnapshots
        self.log = log
    }

    static let timeFormat: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss (MMM d)"
        return formatter
    }()

    public func userSnapshots() throws -> [WorkspaceSnapshot] {
        try WorkspaceOperations.shared.withLock(workspace) {
            guard FileManager.default.fileExists(atPath: historyFile.path) else { return [] }
            let data = try Data(contentsOf: historyFile)
            if String(decoding: data, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return [] }
            guard let array = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]],
                  let parsed = Optional(array.compactMap(Self.snapshot(from:))), parsed.count == array.count else {
                try setAsideDamagedHistory()
                return []
            }
            return parsed.sorted { $0.timestamp > $1.timestamp }
        }
    }

    private func setAsideDamagedHistory() throws {
        let aside = appDirectory.appendingPathComponent("workspace_history.damaged-\(Int64(Date().timeIntervalSince1970 * 1000)).json")
        try FileManager.default.moveItem(at: historyFile, to: aside)
        log("[History Error] Version history was unreadable; kept as \(aside.lastPathComponent) and started a new list")
    }

    static func snapshot(from object: [String: Any]) -> WorkspaceSnapshot? {
        guard let id = object["id"] as? String, let files = object["files"] as? [String: String] else { return nil }
        let timestamp = (object["timestamp"] as? NSNumber)?.int64Value ?? 0
        return WorkspaceSnapshot(id: id, timestamp: timestamp,
                                 formattedTime: object["formattedTime"] as? String ?? timeFormat.string(from: Date(timeIntervalSince1970: Double(timestamp) / 1000)),
                                 label: object["label"] as? String ?? "Snapshot", files: files)
    }

    static func json(_ snapshot: WorkspaceSnapshot) -> [String: Any] {
        ["id": snapshot.id, "timestamp": snapshot.timestamp, "formattedTime": snapshot.formattedTime,
         "label": snapshot.label, "files": snapshot.files]
    }

    public func snapshots() throws -> [WorkspaceSnapshot] {
        var result = try userSnapshots()
        if let initial = initialSnapshot() { result.append(initial) }
        return result
    }

    public func initialSnapshot() -> WorkspaceSnapshot? {
        guard let data = try? Data(contentsOf: initialFile),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return Self.snapshot(from: object)
    }

    /// Known UTF-8 text files of the workspace; other files stay on disk outside snapshots.
    func textFiles() -> [String: String] {
        var files: [String: String] = [:]
        for entry in WorkspaceFiles.regularFiles(workspace) where WorkspaceFiles.isHistoryText(entry.relativePath) {
            let name = entry.relativePath
            if WorkspaceFiles.normalize(name) == name, let data = try? Data(contentsOf: entry.url), let text = WorkspaceFiles.decodeUTF8(data) {
                files[name] = text
            } else {
                log("[History] Not versioned (not valid UTF-8 text or unsupported name): \(name)")
            }
        }
        return files
    }

    @discardableResult
    public func captureInitialVersion(label: String, replaceExisting: Bool = false) -> Bool {
        WorkspaceOperations.shared.withLock(workspace) {
            if FileManager.default.fileExists(atPath: initialFile.path) && !replaceExisting { return true }
            let files = textFiles()
            guard !files.isEmpty else { return false }
            let snapshot = WorkspaceSnapshot(id: Self.initialSnapshotId, timestamp: 0, formattedTime: "Initial Version", label: label, files: files)
            do {
                try WorkspaceFiles.atomicWrite(initialFile, try JSONSerialization.data(withJSONObject: Self.json(snapshot)))
                return true
            } catch {
                log("[History Error] Failed to save initial version: \(error)")
                return false
            }
        }
    }

    @discardableResult
    public func saveSnapshot(label: String = "Run Snapshot") -> WorkspaceSnapshot? {
        WorkspaceOperations.shared.withLock(workspace) {
            do {
                let files = textFiles()
                guard !files.isEmpty else { return nil }
                var existing = try userSnapshots()
                if let latest = existing.first, latest.files == files {
                    log("[History] Current workspace identical to latest snapshot; skipping duplicate.")
                    return latest
                }
                let now = Int64(Date().timeIntervalSince1970 * 1000)
                let snapshot = WorkspaceSnapshot(id: "snap_\(UUID().uuidString.lowercased())", timestamp: now,
                                                 formattedTime: Self.timeFormat.string(from: Date()), label: label, files: files)
                existing.insert(snapshot, at: 0)
                let limit = min(max(maxSnapshots, 1), 20)
                if existing.count > limit { existing.removeLast(existing.count - limit) }
                try write(existing)
                log("[History] Saved version snapshot '\(snapshot.formattedTime)' (\(existing.count)/\(limit) stored)")
                return snapshot
            } catch {
                log("[History Error] Failed to save snapshot: \(error)")
                return nil
            }
        }
    }

    private func write(_ snapshots: [WorkspaceSnapshot]) throws {
        try WorkspaceFiles.atomicWrite(historyFile, try JSONSerialization.data(withJSONObject: snapshots.map(Self.json)))
    }

    /// Takes the mandatory pre-restore snapshot, then restores text files only.
    public func restore(snapshotId: String) throws {
        try WorkspaceOperations.shared.run(workspace, replacement: true) {
            guard let target = try snapshots().first(where: { $0.id == snapshotId }) else {
                throw WorkspaceError.notFound("Snapshot not found")
            }
            guard saveSnapshot(label: "Before restoring \(target.formattedTime)") != nil else {
                throw WorkspaceError.failed("Could not save current version before restore")
            }
            let result = try WorkspaceOperations.restoreText(workspace, snapshot: target.files)
            if !result.keptUnreadable.isEmpty { log("[History] Left untouched (not valid UTF-8 text): \(result.keptUnreadable.joined(separator: ", "))") }
            log("[History] Successfully restored snapshot from \(target.formattedTime)")
        }
    }

    public func clear() throws {
        try WorkspaceOperations.shared.withLock(workspace) {
            if FileManager.default.fileExists(atPath: historyFile.path) { try FileManager.default.removeItem(at: historyFile) }
        }
    }
}
