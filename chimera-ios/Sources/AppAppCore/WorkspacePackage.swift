import Foundation

/// ZIP export of selected workspace files and bounded, Zip-Slip-safe extraction, following
/// `WorkspacePackageManager.kt`. Archives produced here use the same layout as Android's
/// Share & Package (relative paths at the root), so packages move freely between hosts.
public enum WorkspacePackage {
    public struct Limits {
        public var entries = 1024
        public var entryBytes = 8 * 1024 * 1024
        public var totalBytes = 32 * 1024 * 1024
        public var archiveBytes = 64 * 1024 * 1024
        public init() {}
    }

    public static func sanitizePackageName(_ raw: String, defaultName: String = "my-app") -> String {
        var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasSuffix(".zip") { trimmed.removeLast(4) }
        let clean = String(String.UnicodeScalarView(trimmed.unicodeScalars.map { WorkspaceFiles.isSafe($0) ? $0 : "_" }))
        return clean.trimmingCharacters(in: .whitespaces).isEmpty ? defaultName : clean
    }

    /// Writes the selected files (relative paths) that exist as regular files.
    public static func export(workspace: URL, selected: [String], to archive: URL) throws {
        let files = WorkspaceFiles(root: workspace)
        let writer = try ZipWriter(url: archive)
        for name in selected.sorted() {
            let url = try files.url(name)
            guard WorkspaceFiles.isRegularFile(url) else { continue }
            let attributes = try? FileManager.default.attributesOfItem(atPath: url.path)
            let modified = attributes?[.modificationDate] as? Date ?? Date()
            try writer.add(name: WorkspaceFiles.normalize(name) ?? name, data: Data(contentsOf: url), modified: modified)
        }
        try writer.finish()
    }

    /// Reject ambiguous ZIP paths rather than normalizing them into a different file.
    public static func checkedDestination(root: URL, path: String) throws -> URL {
        let segments = path.split(separator: "/", omittingEmptySubsequences: false)
        guard !path.trimmingCharacters(in: .whitespaces).isEmpty, !path.hasPrefix("/"), !path.contains("\\"), !path.contains("\u{0}"),
              segments.allSatisfy({ !$0.isEmpty && $0 != "." && $0 != ".." }) else {
            throw ZipError.unsafePath(path)
        }
        let base = root.standardizedFileURL
        let target = base.appendingPathComponent(path).standardizedFileURL
        guard WorkspaceFiles.isStrictlyInside(root: base.path, candidate: target.path) else { throw ZipError.unsafePath(path) }
        return target
    }

    /// Extracts into an empty `destination`. Every entry, including skipped metadata and
    /// directories, counts toward the limits. Returns the extracted file paths.
    @discardableResult
    public static func extract(archive: URL, to destination: URL, limits: Limits = Limits(),
                               isCancelled: () -> Bool = { false }) throws -> [String] {
        if WorkspaceFiles.fileSize(archive) > Int64(limits.archiveBytes) { throw ZipError.limit("ZIP exceeds size limit") }
        let reader = try ZipReader(url: archive)
        guard reader.entries.count <= limits.entries else { throw ZipError.limit("Too many ZIP entries") }
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        var seen = Set<String>()
        var imported: [String] = []
        var total = 0
        for entry in reader.entries {
            if isCancelled() { throw CancellationError() }
            let name = entry.name
            let skipped = name.hasPrefix("__MACOSX") || name.contains(".DS_Store")
            if entry.uncompressedSize > limits.entryBytes { throw ZipError.limit("ZIP exceeds size limit") }
            total += entry.uncompressedSize
            if total > limits.totalBytes { throw ZipError.limit("ZIP exceeds size limit") }
            if skipped { continue }
            let relative = name.hasSuffix("/") ? String(name.dropLast()) : name
            let target = try checkedDestination(root: destination, path: relative)
            guard seen.insert(target.path).inserted else { throw ZipError.malformed("Duplicate ZIP entry: \(name)") }
            if entry.isDirectory {
                try FileManager.default.createDirectory(at: target, withIntermediateDirectories: true)
                continue
            }
            let bytes = try reader.extract(entry, limit: limits.entryBytes)
            try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
            try WorkspaceFiles.atomicWrite(target, bytes)
            imported.append(relative)
        }
        return imported
    }
}
