import Foundation
import CryptoKit

/// One stable origin per sandbox. Only the installed bundle supplies executable files.
public enum StandaloneWorkspace {
    struct Policy: Hashable {
        let appID: String
        let seeds: Set<String>
        let protected: Set<String>
        let payload: URL

        func allows(_ path: String) -> Bool {
            guard WorkspaceFiles.normalize(path) == path,
                  !protected.contains(path.lowercased()) else { return false }
            let ext = (path as NSString).pathExtension.lowercased()
            return ["json", "txt", "jpg", "jpeg", "png", "webp", "mp3", "m4a", "wav"].contains(ext)
        }
    }

    private struct Manifest: Decodable {
        struct Update: Decodable {
            let appId: String
            let seedFiles: [String]?
        }
        let app2Update: Update
    }

    public static func open(payload: URL, root: URL) throws -> SubappRecord {
        let files = WorkspaceFiles(root: payload)
        let update = try JSONDecoder().decode(Manifest.self, from: files.readBytes("manifest.json")).app2Update
        let seeds = Set(update.seedFiles ?? [])
        let entries = WorkspaceFiles.regularFiles(payload).sorted { $0.relativePath < $1.relativePath }
        let names = Set(entries.map(\.relativePath))
        let policy = Policy(appID: update.appId, seeds: seeds,
                            protected: Set(names.subtracting(seeds).map { $0.lowercased() }), payload: payload)
        guard names.contains("index.html"), seeds.isSubset(of: names),
              seeds.allSatisfy(policy.allows), !update.appId.isEmpty else {
            throw WorkspaceError.failed("Invalid bundled app or unsupported seed type")
        }
        let record = SubappRecord(id: "00000000-0000-4000-8000-000000000001",
                                  directory: root.appendingPathComponent("Standalone"), standalonePolicy: policy)
        let workspace = record.workspace
        try WorkspaceOperations.recover(workspace)
        // Fingerprint the actual payload so rebuilding the same version refreshes managed files.
        var digest = SHA256()
        for entry in entries {
            digest.update(data: Data(entry.relativePath.utf8))
            digest.update(data: Data(SHA256.hash(data: try Data(contentsOf: entry.url))))
        }
        let revision = Data(digest.finalize())
        let marker = record.directory.appendingPathComponent("installed.sha256")
        if (try? Data(contentsOf: marker)) == revision,
           WorkspaceFiles.isRegularFile(workspace.appendingPathComponent("index.html")) { return record }

        try WorkspaceOperations.shared.run(workspace) {
            try WorkspaceOperations.replace(workspace) { staged in
                try WorkspaceFiles.copyTree(from: payload, to: staged)
                let destination = WorkspaceFiles(root: staged)
                for entry in WorkspaceFiles.regularFiles(workspace) where policy.allows(entry.relativePath) {
                    try destination.writeBytes(entry.relativePath, Data(contentsOf: entry.url))
                }
            }
            try WorkspaceFiles.atomicWrite(marker, revision)
        }
        return record
    }

    private struct Backup: Codable {
        let format: Int
        let appID: String
        let files: [String: String]
    }

    public static let maxBackupBytes = 96 * 1024 * 1024

    public static func backup(_ record: SubappRecord) throws -> Data {
        guard let policy = record.standalonePolicy else { throw WorkspaceError.failed("No standalone app") }
        return try WorkspaceOperations.shared.withLock(record.workspace) {
            let source = WorkspaceFiles(root: record.workspace)
            var files = [String: String]()
            for path in policy.seeds where path.hasSuffix(".json") {
                files[path] = try source.readText(path, maximum: BridgeFileLimits.maxTextBytes)
            }
            let result = try JSONEncoder().encode(Backup(format: 1, appID: policy.appID, files: files))
            guard result.count <= maxBackupBytes else { throw WorkspaceError.tooLarge("Backup is too large") }
            return result
        }
    }

    /// Why a chosen backup cannot be restored; `code` is what `hostSettings.chooseRestore()` reports.
    public struct BackupError: Error, Equatable {
        public let code: String
        public let message: String
    }

    /// Whether the app has JSON data to back up.
    public static func canBackup(_ record: SubappRecord) -> Bool {
        record.standalonePolicy?.seeds.contains { $0.hasSuffix(".json") } == true
    }

    /// Checks a backup without changing anything; returns how many files a restore would write.
    @discardableResult
    public static func inspect(_ data: Data, for record: SubappRecord) throws -> Int {
        try validated(data, for: record).count
    }

    private static func validated(_ data: Data, for record: SubappRecord) throws -> [String: String] {
        guard data.count <= maxBackupBytes else { throw BackupError(code: "too_large", message: "The backup is too large.") }
        guard let policy = record.standalonePolicy else { throw BackupError(code: "unavailable", message: "Data backup is unavailable for this app.") }
        guard let backup = try? JSONDecoder().decode(Backup.self, from: data) else {
            throw BackupError(code: "invalid_file", message: "This is not a data backup.")
        }
        guard backup.format == 1 else { throw BackupError(code: "unsupported_format", message: "This backup format is not supported.") }
        guard backup.appID == policy.appID else { throw BackupError(code: "wrong_app", message: "This backup belongs to another app.") }
        guard !backup.files.isEmpty else { throw BackupError(code: "empty", message: "The backup has no data.") }
        let defaults = WorkspaceFiles(root: policy.payload)
        for (path, text) in backup.files {
            guard policy.seeds.contains(path), path.hasSuffix(".json"), policy.allows(path), text.utf8.count <= BridgeFileLimits.maxTextBytes,
                  let object = try? JSONSerialization.jsonObject(with: Data(text.utf8)),
                  let existing = try? JSONSerialization.jsonObject(with: defaults.readBytes(path)),
                  (object is [Any]) == (existing is [Any]) else {
                throw BackupError(code: "invalid_file", message: "Invalid backup data for \(path)")
            }
        }
        return backup.files
    }

    public static func restore(_ data: Data, to record: SubappRecord) throws {
        let chosen = try validated(data, for: record)
        try WorkspaceOperations.shared.run(record.workspace) {
            try WorkspaceOperations.replace(record.workspace) { staged in
                try WorkspaceFiles.copyTree(from: record.workspace, to: staged)
                let files = WorkspaceFiles(root: staged)
                for (path, text) in chosen { try files.writeText(path, text) }
            }
        }
    }
}
