import Foundation

/// Limits for file operations that subapp JavaScript requests through the bridge. They match the
/// Android host (`BridgeFileLimits`) so a subapp behaves the same on both platforms.
public enum BridgeFileLimits {
    public static let maxPathChars = 512
    public static let maxSegmentChars = 255
    public static let maxSegments = 16
    public static let maxTextBytes = 16 * 1024 * 1024
    public static let maxBinaryBytes = 6 * 1024 * 1024
    public static let maxBase64Chars = 8_400_000
    public static let workspaceQuotaBytes: Int64 = 512 * 1024 * 1024
}

public enum WorkspacePath: Equatable {
    case valid(relative: String, url: URL)
    case invalid(String)
}

public enum WorkspaceError: Error, Equatable, CustomStringConvertible {
    case invalidPath(String)
    case notFound(String)
    case tooLarge(String)
    case failed(String)

    public var description: String {
        switch self {
        case .invalidPath(let m), .notFound(let m), .tooLarge(let m), .failed(let m): return m
        }
    }
}

/// One path and byte-I/O implementation shared by the bridge, editor, asset server and imports.
/// Mirrors `WorkspaceFiles.kt`: the same validator, the same reserved temporary prefix and the same
/// atomic-replacement rule. Callers hold the workspace lock for mutations.
public struct WorkspaceFiles {
    public static let temporaryPrefix = ".app2-write-"
    public let root: URL

    public init(root: URL) { self.root = root.standardizedFileURL }

    public func url(_ path: String) throws -> URL {
        switch Self.resolve(root: root, rawPath: path) {
        case .valid(_, let url): return url
        case .invalid(let reason): throw WorkspaceError.invalidPath(reason)
        }
    }

    public func readBytes(_ path: String, maximum: Int = .max) throws -> Data {
        let target = try url(path)
        guard Self.isRegularFile(target) else { throw WorkspaceError.notFound("File does not exist: \(path)") }
        let size = Self.fileSize(target)
        guard size <= Int64(maximum) else { throw WorkspaceError.tooLarge("File exceeds read limit") }
        let data = try Data(contentsOf: target)
        guard data.count <= maximum else { throw WorkspaceError.tooLarge("File exceeds read limit") }
        return data
    }

    /// Strict UTF-8: invalid bytes are an error, never silently replaced.
    public func readText(_ path: String, maximum: Int = .max) throws -> String {
        let data = try readBytes(path, maximum: maximum)
        guard let text = Self.decodeUTF8(data) else { throw WorkspaceError.failed("File is not valid UTF-8: \(path)") }
        return text
    }

    public func writeBytes(_ path: String, _ data: Data) throws { try Self.atomicWrite(try url(path), data) }
    public func writeText(_ path: String, _ text: String) throws { try writeBytes(path, Data(text.utf8)) }

    /// Appends to a bounded log. Never creates the workspace root, so a line queued for a deleted
    /// app cannot resurrect it.
    public func appendBounded(_ path: String, _ content: String, maxBytes: Int = 200_000) throws {
        var isDirectory: ObjCBool = false
        guard FileManager.default.fileExists(atPath: root.path, isDirectory: &isDirectory), isDirectory.boolValue else {
            throw WorkspaceError.failed("Workspace no longer exists")
        }
        let target = try url(path)
        try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        if Self.fileSize(target) > Int64(maxBytes) {
            try writeBytes(path, Self.truncatedLog(try readBytes(path), keep: maxBytes / 2))
        }
        if !FileManager.default.fileExists(atPath: target.path) {
            FileManager.default.createFile(atPath: target.path, contents: nil)
        }
        let handle = try FileHandle(forWritingTo: target)
        defer { try? handle.close() }
        try handle.seekToEnd()
        try handle.write(contentsOf: Data(content.utf8))
    }

    // MARK: - Static helpers

    public static func decodeUTF8(_ data: Data) -> String? { String(data: data, encoding: .utf8) }

    public static func truncatedLog(_ data: Data, keep: Int) -> Data {
        let tail = data.suffix(keep)
        let text = String(decoding: tail, as: UTF8.self)
        return Data(("[System] Log truncated\n" + text).utf8)
    }

    /// Failed writes leave the old file intact; publication is a same-directory atomic rename.
    public static func atomicWrite(_ target: URL, _ data: Data) throws {
        let fm = FileManager.default
        if isSymbolicLink(target) { throw WorkspaceError.failed("Symbolic link at destination") }
        var isDirectory: ObjCBool = false
        if fm.fileExists(atPath: target.path, isDirectory: &isDirectory), isDirectory.boolValue {
            throw WorkspaceError.failed("Directory at destination")
        }
        let parent = target.deletingLastPathComponent()
        try fm.createDirectory(at: parent, withIntermediateDirectories: true)
        let temporary = parent.appendingPathComponent("\(temporaryPrefix)\(UUID().uuidString).tmp")
        defer { try? fm.removeItem(at: temporary) }
        guard fm.createFile(atPath: temporary.path, contents: nil) else {
            throw WorkspaceError.failed("Could not create temporary file")
        }
        let handle = try FileHandle(forWritingTo: temporary)
        do {
            try handle.write(contentsOf: data)
            try handle.synchronize()
            try handle.close()
        } catch {
            try? handle.close()
            throw error
        }
        // rename(2) atomically replaces the destination within one directory.
        guard rename(temporary.path, target.path) == 0 else {
            throw WorkspaceError.failed("Could not publish file (errno \(errno))")
        }
    }

    public static let historyTextExtensions: Set<String> = [
        "html", "htm", "css", "js", "mjs", "json", "txt", "md", "svg", "csv", "tsv", "yaml", "yml", "xml", "py", "ts",
    ]

    public static func isHistoryText(_ path: String) -> Bool {
        guard let dot = path.lastIndex(of: ".") else { return false }
        return historyTextExtensions.contains(path[path.index(after: dot)...].lowercased())
    }

    static func isISOControl(_ scalar: Unicode.Scalar) -> Bool {
        (0x00...0x1F).contains(scalar.value) || (0x7F...0x9F).contains(scalar.value)
    }

    public static func isSafe(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar {
        case "A"..."Z", "a"..."z", "0"..."9", ".", "_", "-": return true
        default: return false
        }
    }

    /// Validates a bridge path and returns its normalized form without touching the disk, using
    /// exactly the Android rules: rejects empty paths, trailing slashes, `..`, backslashes, control
    /// characters and over-long paths; maps other unsafe characters to `_` for compatibility.
    public static func normalize(_ rawPath: String, onInvalid: (String) -> Void = { _ in }) -> String? {
        func invalid(_ reason: String) -> String? { onInvalid(reason); return nil }
        if rawPath.isEmpty { return invalid("empty path") }
        if rawPath.utf16.count > BridgeFileLimits.maxPathChars {
            return invalid("path exceeds \(BridgeFileLimits.maxPathChars) characters")
        }
        for scalar in rawPath.unicodeScalars {
            if isISOControl(scalar) { return invalid("control character in path") }
            if scalar == "\\" { return invalid("backslash in path") }
        }
        if rawPath.hasSuffix("/") { return invalid("path ends with a slash") }
        let segments = rawPath.split(separator: "/", omittingEmptySubsequences: false)
            .map { segment -> String in
                let trimmed = trimJava(String(segment))
                var mapped = String.UnicodeScalarView()
                for scalar in trimmed.unicodeScalars { mapped.append(isSafe(scalar) ? scalar : "_") }
                return String(mapped)
            }
            .filter { !$0.isEmpty && $0 != "." }
        if segments.isEmpty { return invalid("empty path") }
        if segments.count > BridgeFileLimits.maxSegments {
            return invalid("path nests deeper than \(BridgeFileLimits.maxSegments) segments")
        }
        for segment in segments {
            if segment.hasPrefix(temporaryPrefix) { return invalid("reserved temporary path") }
            if segment == ".." { return invalid("parent-directory segment") }
            if segment.utf16.count > BridgeFileLimits.maxSegmentChars {
                return invalid("segment exceeds \(BridgeFileLimits.maxSegmentChars) characters")
            }
        }
        return segments.joined(separator: "/")
    }

    /// Kotlin's `trim()` removes leading and trailing characters up to and including U+0020.
    static func trimJava(_ text: String) -> String {
        let scalars = Array(text.unicodeScalars)
        var start = 0, end = scalars.count
        while start < end, scalars[start].value <= 0x20 { start += 1 }
        while end > start, scalars[end - 1].value <= 0x20 { end -= 1 }
        var view = String.UnicodeScalarView()
        view.append(contentsOf: scalars[start..<end])
        return String(view)
    }

    /// Syntax via `normalize`, no symbolic link at any existing component below the root, and
    /// containment on an exact path boundary.
    public static func resolve(root: URL, rawPath: String) -> WorkspacePath {
        var reason = ""
        guard let relative = normalize(rawPath, onInvalid: { reason = $0 }) else { return .invalid(reason) }
        let rootURL = root.standardizedFileURL.resolvingSymlinksInPath()
        var current = rootURL
        for segment in relative.split(separator: "/") {
            current = current.appendingPathComponent(String(segment))
            if isSymbolicLink(current) { return .invalid("symbolic link in path") }
        }
        guard isStrictlyInside(root: rootURL.path, candidate: current.standardizedFileURL.path) else {
            return .invalid("path resolves outside the workspace")
        }
        return .valid(relative: relative, url: current)
    }

    public static func isStrictlyInside(root: String, candidate: String) -> Bool {
        let prefix = root.hasSuffix("/") ? root : root + "/"
        return candidate.count > prefix.count && candidate.hasPrefix(prefix)
    }

    public static func isSymbolicLink(_ url: URL) -> Bool {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path) else { return false }
        return attributes[.type] as? FileAttributeType == .typeSymbolicLink
    }

    public static func isRegularFile(_ url: URL) -> Bool {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path) else { return false }
        return attributes[.type] as? FileAttributeType == .typeRegular
    }

    public static func isDirectory(_ url: URL) -> Bool {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path) else { return false }
        return attributes[.type] as? FileAttributeType == .typeDirectory
    }

    public static func fileSize(_ url: URL) -> Int64 {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path) else { return 0 }
        return (attributes[.size] as? NSNumber)?.int64Value ?? 0
    }

    public static func modificationMillis(_ url: URL) -> Int64 {
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: url.path),
              let date = attributes[.modificationDate] as? Date else { return 0 }
        return Int64((date.timeIntervalSince1970 * 1000).rounded())
    }

    public struct Entry: Equatable {
        public let relativePath: String
        public let url: URL
        public let size: Int64
        public let lastModified: Int64
    }

    /// Regular files below `root`, never descending through a symbolic link and hiding reserved
    /// temporary files. Sorted by relative path for deterministic listings and archives.
    public static func regularFiles(_ root: URL) -> [Entry] {
        let base = root.standardizedFileURL.resolvingSymlinksInPath()
        guard isDirectory(base) else { return [] }
        var result: [Entry] = []
        func walk(_ directory: URL, _ prefix: String) {
            guard let names = try? FileManager.default.contentsOfDirectory(atPath: directory.path) else { return }
            for name in names.sorted() {
                let child = directory.appendingPathComponent(name)
                let relative = prefix.isEmpty ? name : "\(prefix)/\(name)"
                if isSymbolicLink(child) { continue }
                if isDirectory(child) { walk(child, relative); continue }
                if name.hasPrefix(temporaryPrefix) || !isRegularFile(child) { continue }
                result.append(Entry(relativePath: relative, url: child, size: fileSize(child), lastModified: modificationMillis(child)))
            }
        }
        walk(base, "")
        return result.sorted { $0.relativePath < $1.relativePath }
    }

    public static func usedBytes(_ root: URL) -> Int64 { regularFiles(root).reduce(0) { $0 + $1.size } }

    /// Copies regular files only, refusing symbolic links, and skipping reserved temporary files.
    public static func copyTree(from source: URL, to destination: URL) throws {
        guard isDirectory(source), !isSymbolicLink(source) else { throw WorkspaceError.failed("Source is not a directory") }
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        for entry in regularFiles(source) {
            let target = destination.appendingPathComponent(entry.relativePath)
            try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
            try atomicWrite(target, try Data(contentsOf: entry.url))
        }
    }

    public static func printable(_ rawPath: String) -> String {
        let clipped = rawPath.count > 120 ? String(rawPath.prefix(120)) + "..." : rawPath
        return String(String.UnicodeScalarView(clipped.unicodeScalars.map { isISOControl($0) ? "?" : $0 }))
    }

    /// MIME types served for workspace files; the same list as Android's `getMimeType`, plus types
    /// WebKit needs for module scripts and media.
    public static func mimeType(_ path: String) -> String {
        let lower = path.lowercased()
        let ext = lower.split(separator: ".").last.map(String.init) ?? ""
        switch ext {
        case "html", "htm": return "text/html"
        case "css": return "text/css"
        case "js", "mjs": return "text/javascript"
        case "json": return "application/json"
        case "svg": return "image/svg+xml"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        case "ico": return "image/x-icon"
        case "woff2": return "font/woff2"
        case "woff": return "font/woff"
        case "ttf": return "font/ttf"
        case "otf": return "font/otf"
        case "txt", "log": return "text/plain"
        case "md": return "text/markdown"
        case "csv": return "text/csv"
        case "xml": return "application/xml"
        case "wasm": return "application/wasm"
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "ogg": return "audio/ogg"
        case "m4a": return "audio/mp4"
        case "mp4": return "video/mp4"
        case "webm": return "video/webm"
        case "pdf": return "application/pdf"
        case "zip": return "application/zip"
        default: return "application/octet-stream"
        }
    }
}
