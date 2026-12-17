import Foundation

/// Validated file operations for one workspace, as exposed to subapp JavaScript. Every method
/// returns the bridge's historical failure value (`""`, `false`) and logs the reason instead of
/// throwing, exactly like `BridgeWorkspaceFiles.kt`. Callers hold the workspace lock.
public struct BridgeWorkspaceFiles {
    public let root: URL
    let log: (String) -> Void

    public init(root: URL, log: @escaping (String) -> Void = { _ in }) {
        self.root = root
        self.log = log
    }

    public func writeText(_ rawPath: String, _ content: String) -> Bool {
        if content.utf16.count > BridgeFileLimits.maxTextBytes {
            return refuse("write", rawPath, "content exceeds \(BridgeFileLimits.maxTextBytes) bytes")
        }
        let bytes = Data(content.utf8)
        if bytes.count > BridgeFileLimits.maxTextBytes {
            return refuse("write", rawPath, "content exceeds \(BridgeFileLimits.maxTextBytes) bytes")
        }
        guard let path = resolveOrLog("write", rawPath) else { return false }
        guard store(path, bytes) else { return false }
        log("[Storage] Wrote \(content.utf16.count) chars to workspace file '\(path.relative)' (\(bytes.count) bytes)")
        return true
    }

    public func readText(_ rawPath: String) -> String {
        guard let path = resolveOrLog("read", rawPath),
              let bytes = load(path, maximum: BridgeFileLimits.maxTextBytes) else { return "" }
        // Android decodes leniently here (`String(bytes, UTF_8)`), replacing malformed sequences.
        let content = String(decoding: bytes, as: UTF8.self)
        log("[Storage] Read \(content.utf16.count) chars from workspace file '\(path.relative)'")
        return content
    }

    /// Accepts a bare base64 payload or a `data:<mime>;base64,...` URL.
    public func writeBase64(_ rawPath: String, _ base64: String) -> Bool {
        if base64.utf16.count > BridgeFileLimits.maxBase64Chars {
            return refuse("write", rawPath, "\(base64.utf16.count) base64 chars exceeds cap of \(BridgeFileLimits.maxBase64Chars)")
        }
        var payload = base64
        if base64.hasPrefix("data:") {
            if let range = base64.range(of: "base64,") { payload = String(base64[range.upperBound...]) } else { payload = "" }
        }
        if payload.isEmpty { return refuse("write", rawPath, "empty base64 payload") }
        guard let bytes = Self.decodeMimeBase64(payload) else {
            return refuse("write", rawPath, "invalid base64")
        }
        if bytes.count > BridgeFileLimits.maxBinaryBytes {
            return refuse("write", rawPath, "decoded \(bytes.count) bytes exceeds \(BridgeFileLimits.maxBinaryBytes) bytes")
        }
        guard let path = resolveOrLog("write", rawPath) else { return false }
        guard store(path, bytes) else { return false }
        log("[Storage] Wrote binary '\(path.relative)' (\(bytes.count) bytes)")
        return true
    }

    /// Java's MIME decoder: ignores characters outside the base64 alphabet (line breaks) and
    /// tolerates missing padding.
    static func decodeMimeBase64(_ text: String) -> Data? {
        var cleaned = String.UnicodeScalarView()
        for scalar in text.unicodeScalars {
            switch scalar {
            case "A"..."Z", "a"..."z", "0"..."9", "+", "/": cleaned.append(scalar)
            case "=": break
            default: continue
            }
        }
        var body = String(cleaned)
        let remainder = body.count % 4
        if remainder == 1 { return nil }
        if remainder > 0 { body += String(repeating: "=", count: 4 - remainder) }
        return Data(base64Encoded: body)
    }

    public func readBase64(_ rawPath: String) -> String {
        guard let path = resolveOrLog("read", rawPath),
              let bytes = load(path, maximum: BridgeFileLimits.maxBinaryBytes) else { return "" }
        log("[Storage] Read binary '\(path.relative)' (\(bytes.count) bytes)")
        return bytes.base64EncodedString()
    }

    public func exists(_ rawPath: String) -> Bool {
        guard case .valid(_, let url) = WorkspaceFiles.resolve(root: root, rawPath: rawPath) else { return false }
        return WorkspaceFiles.isRegularFile(url)
    }

    /// Deletes one regular file, then removes parent directories left empty, up to the root.
    public func delete(_ rawPath: String) -> Bool {
        guard let path = resolveOrLog("delete", rawPath) else { return false }
        guard WorkspaceFiles.isRegularFile(path.url) else { return false }
        do {
            try FileManager.default.removeItem(at: path.url)
            log("[Storage] Deleted file '\(path.relative)': true")
            let rootPath = root.standardizedFileURL.resolvingSymlinksInPath().path
            var parent = path.url.deletingLastPathComponent()
            while WorkspaceFiles.isStrictlyInside(root: rootPath, candidate: parent.path) {
                guard let children = try? FileManager.default.contentsOfDirectory(atPath: parent.path), children.isEmpty,
                      (try? FileManager.default.removeItem(at: parent)) != nil else { break }
                parent = parent.deletingLastPathComponent()
            }
            return true
        } catch {
            log("[Storage Error] Failed to delete file '\(path.relative)': \(error.localizedDescription)")
            return false
        }
    }

    public func list() -> [WorkspaceFiles.Entry] { WorkspaceFiles.regularFiles(root) }

    /// `[{name,size,lastModified}]` as JSON text, the format `listFiles()` has always returned.
    public func listJSON() -> String {
        let array = list().map { ["name": $0.relativePath, "size": $0.size, "lastModified": $0.lastModified] as [String: Any] }
        return JSON.string(array) ?? "[]"
    }

    struct Resolved { let relative: String; let url: URL }

    private func store(_ path: Resolved, _ bytes: Data) -> Bool {
        if WorkspaceFiles.isDirectory(path.url) { return refuse("write", path.relative, "a directory exists at this path") }
        let existing = WorkspaceFiles.isRegularFile(path.url) ? WorkspaceFiles.fileSize(path.url) : 0
        let usage = WorkspaceFiles.usedBytes(root)
        if usage - existing + Int64(bytes.count) > BridgeFileLimits.workspaceQuotaBytes {
            return refuse("write", path.relative, "workspace quota of \(BridgeFileLimits.workspaceQuotaBytes) bytes would be exceeded (\(usage) bytes used)")
        }
        do {
            try WorkspaceFiles.atomicWrite(path.url, bytes)
            return true
        } catch {
            log("[Storage Error] Failed to write file '\(path.relative)': \(error)")
            return false
        }
    }

    private func load(_ path: Resolved, maximum: Int) -> Data? {
        guard WorkspaceFiles.isRegularFile(path.url) else {
            log("[Storage] File '\(path.relative)' does not exist yet.")
            return nil
        }
        let size = WorkspaceFiles.fileSize(path.url)
        if size > Int64(maximum) {
            log("[Storage Error] '\(path.relative)' is \(size) bytes; exceeds read cap of \(maximum) bytes")
            return nil
        }
        do { return try Data(contentsOf: path.url) } catch {
            log("[Storage Error] Failed to read file '\(path.relative)': \(error.localizedDescription)")
            return nil
        }
    }

    private func resolveOrLog(_ operation: String, _ rawPath: String) -> Resolved? {
        switch WorkspaceFiles.resolve(root: root, rawPath: rawPath) {
        case .valid(let relative, let url): return Resolved(relative: relative, url: url)
        case .invalid(let reason):
            _ = refuse(operation, rawPath, reason)
            return nil
        }
    }

    @discardableResult
    private func refuse(_ operation: String, _ rawPath: String, _ reason: String) -> Bool {
        log("[Storage Error] Refused \(operation) of '\(WorkspaceFiles.printable(rawPath))': \(reason)")
        return false
    }
}

/// Small JSON helpers over JSONSerialization; the bridge exchanges plain JSON text.
public enum JSON {
    public static func string(_ value: Any) -> String? {
        guard JSONSerialization.isValidJSONObject(value) || value is String || value is NSNumber || value is NSNull else { return nil }
        guard let data = try? JSONSerialization.data(withJSONObject: value, options: [.fragmentsAllowed, .withoutEscapingSlashes]) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    public static func parse(_ text: String) -> Any? {
        try? JSONSerialization.jsonObject(with: Data(text.utf8), options: [.fragmentsAllowed])
    }

    public static func object(_ text: String) -> [String: Any]? { parse(text) as? [String: Any] }

    /// JSON string literal for embedding text in JavaScript.
    public static func quote(_ text: String) -> String { string(text) ?? "\"\"" }
}
