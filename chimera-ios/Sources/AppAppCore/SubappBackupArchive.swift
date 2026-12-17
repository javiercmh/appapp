import CryptoKit
import Foundation

/// Portable workspace-only backup in Android's `app2-subapps` v1 format: `backup.json` lists every
/// app directory (`apps/<n>`) with each file's size and SHA-256, followed by the files. Backups
/// made on either platform restore on the other.
public enum SubappBackupArchive {
    static let format = "app2-subapps"
    static let manifestName = "backup.json"
    static let maxBytes: Int64 = 2 * 1024 * 1024 * 1024
    static let maxFileBytes: Int64 = 512 * 1024 * 1024
    static let maxEntries = 100_000

    public static func sha256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    public static func create(workspaces: [URL], archive: URL) throws {
        var total: Int64 = 0, count = 0
        var apps: [[String: Any]] = []
        for (index, workspace) in workspaces.enumerated() {
            guard WorkspaceFiles.isRegularFile(workspace.appendingPathComponent("index.html")),
                  WorkspaceFiles.isRegularFile(workspace.appendingPathComponent("manifest.json")) else {
                throw WorkspaceError.failed("A subapp is missing index.html or manifest.json")
            }
            var files: [[String: Any]] = []
            for entry in WorkspaceFiles.regularFiles(workspace) {
                _ = try WorkspacePackage.checkedDestination(root: workspace, path: entry.relativePath)
                guard entry.size <= maxFileBytes else { throw WorkspaceError.tooLarge("Backup file exceeds 512 MB: \(entry.relativePath)") }
                total += entry.size; count += 1
                guard total <= maxBytes, count < maxEntries else { throw WorkspaceError.tooLarge("Backup exceeds 2 GB or 100,000 files") }
                files.append(["path": entry.relativePath, "size": entry.size, "sha256": sha256(try Data(contentsOf: entry.url))])
            }
            apps.append(["directory": "apps/\(index)", "files": files])
        }
        let manifest = try JSONSerialization.data(withJSONObject: ["format": format, "version": 1, "apps": apps], options: [.sortedKeys])
        let writer = try ZipWriter(url: archive)
        try writer.add(name: manifestName, data: manifest)
        for (index, app) in apps.enumerated() {
            for file in app["files"] as! [[String: Any]] {
                let path = file["path"] as! String
                try writer.add(name: "apps/\(index)/\(path)", data: Data(contentsOf: workspaces[index].appendingPathComponent(path)))
            }
        }
        try writer.finish()
    }

    /// Fully validates into an empty staging directory before any app is published. Returns one
    /// workspace directory per app, in archive order.
    public static func validate(archive: URL, staging: URL) throws -> [URL] {
        let fm = FileManager.default
        guard WorkspaceFiles.fileSize(archive) <= maxBytes else { throw WorkspaceError.tooLarge("Backup exceeds size limit") }
        let reader = try ZipReader(url: archive)
        guard reader.entries.count <= maxEntries else { throw WorkspaceError.tooLarge("Too many backup entries") }
        var seen = Set<String>()
        for entry in reader.entries {
            _ = try WorkspacePackage.checkedDestination(root: staging, path: entry.name)
            guard !entry.isDirectory, seen.insert(entry.name).inserted else {
                throw WorkspaceError.failed("Duplicate or unexpected backup entry: \(entry.name)")
            }
        }
        guard let metadata = reader.entry(named: manifestName) else { throw WorkspaceError.failed("Not an App² subapp backup") }
        let manifestData = try reader.extract(metadata, limit: 16 * 1024 * 1024)
        guard let manifest = try JSONSerialization.jsonObject(with: manifestData) as? [String: Any],
              manifest["format"] as? String == format, (manifest["version"] as? NSNumber)?.intValue == 1,
              let apps = manifest["apps"] as? [[String: Any]] else { throw WorkspaceError.failed("Unsupported backup format") }
        var expected: Set<String> = [manifestName]
        var total: Int64 = 0
        var workspaces: [URL] = []
        for (index, app) in apps.enumerated() {
            guard app["directory"] as? String == "apps/\(index)", let files = app["files"] as? [[String: Any]] else {
                throw WorkspaceError.failed("Invalid backup app directory")
            }
            let workspace = staging.appendingPathComponent("apps/\(index)")
            try fm.createDirectory(at: workspace, withIntermediateDirectories: true)
            var paths = Set<String>()
            for file in files {
                guard let path = file["path"] as? String, let size = (file["size"] as? NSNumber)?.int64Value,
                      let hash = file["sha256"] as? String, hash.count == 64, hash.allSatisfy({ $0.isHexDigit && !$0.isUppercase }),
                      (0...maxFileBytes).contains(size), paths.insert(path).inserted else {
                    throw WorkspaceError.failed("Invalid backup file metadata")
                }
                let destination = try WorkspacePackage.checkedDestination(root: workspace, path: path)
                total += size
                guard total <= maxBytes else { throw WorkspaceError.tooLarge("Backup exceeds 2 GB") }
                let name = "apps/\(index)/\(path)"
                guard expected.insert(name).inserted else { throw WorkspaceError.failed("Duplicate backup file") }
                guard let entry = reader.entry(named: name) else { throw WorkspaceError.failed("Missing backup file: \(name)") }
                guard Int64(entry.uncompressedSize) == size else { throw WorkspaceError.failed("Backup size mismatch: \(name)") }
                let bytes = try reader.extract(entry, limit: Int(size))
                guard sha256(bytes) == hash else { throw WorkspaceError.failed("Backup checksum mismatch: \(name)") }
                try fm.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true)
                try WorkspaceFiles.atomicWrite(destination, bytes)
            }
            guard paths.contains("index.html"), paths.contains("manifest.json") else {
                throw WorkspaceError.failed("Backup app is missing required files")
            }
            workspaces.append(workspace)
        }
        guard expected == seen else { throw WorkspaceError.failed("Unexpected files in backup") }
        return workspaces
    }
}

extension SubappRepository {
    /// Writes every app's workspace into one backup archive, holding each workspace while it is read.
    public func backupAll(to archive: URL) throws {
        let records = try list()
        try WorkspaceOperations.shared.withLock(root) {
            try SubappBackupArchive.create(workspaces: records.map(\.workspace), archive: archive)
        }
    }

    /// Validates a backup, then adds every app as a new copy (existing apps are never overwritten).
    @discardableResult
    public func restoreBackup(_ archive: URL, temporaryDirectory: URL = FileManager.default.temporaryDirectory) throws -> [SubappRecord] {
        let staging = temporaryDirectory.appendingPathComponent("backup-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: staging, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: staging) }
        let workspaces = try SubappBackupArchive.validate(archive: archive, staging: staging)
        return try workspaces.map { try createImported(from: $0) }
    }
}
