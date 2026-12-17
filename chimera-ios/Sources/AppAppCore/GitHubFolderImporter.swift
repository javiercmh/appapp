import Foundation

/// Downloads a public GitHub repository or subfolder into staging, pinned to one commit, with the
/// ZIP import limits (1,024 entries, 8 MiB per file, 32 MiB total). Port of `GitHubFolderImporter.kt`.
public enum GitHubFolderImporter {
    public static let maxEntries = 1024
    public static let maxDepth = 16
    public static let maxFileBytes = 8 * 1024 * 1024
    public static let maxTotalBytes = 32 * 1024 * 1024
    static let maxListingBytes = 4 * 1024 * 1024

    public struct Link: Equatable { public let owner, repo, branch, path: String }
    public struct Imported { public let directory: URL; public let commit: String; public let source: String }

    /// Fetches a URL and returns its body, refusing more than `limit` bytes.
    public typealias Fetch = (URL, Int, String?) async throws -> Data

    public struct Failure: Error, CustomStringConvertible {
        public let description: String
        init(_ message: String) { description = message }
    }

    public static func parse(_ link: String) throws -> Link {
        guard let url = URL(string: link.trimmingCharacters(in: .whitespacesAndNewlines)), url.scheme == "https",
              url.host?.lowercased() == "github.com", url.user == nil, url.password == nil else {
            throw Failure("Use a public github.com folder URL")
        }
        let parts = url.path.split(separator: "/").map(String.init)
        guard parts.count >= 2 else { throw Failure("Use a GitHub repository or folder URL") }
        let owner = parts[0]
        let repo = parts[1].hasSuffix(".git") ? String(parts[1].dropLast(4)) : parts[1]
        var branch = "", path = ""
        if parts.count > 2 {
            guard parts.count >= 4, parts[2] == "tree" else {
                throw Failure("Use a repository URL or a link in the form github.com/owner/repository/tree/branch/folder")
            }
            branch = parts[3]
            path = parts.dropFirst(4).joined(separator: "/")
        }
        let name = "^[A-Za-z0-9_.-]+$"
        guard owner.range(of: name, options: .regularExpression) != nil, repo.range(of: name, options: .regularExpression) != nil else {
            throw Failure("The GitHub URL must identify a repository")
        }
        guard !path.split(separator: "/").contains(where: { $0 == "." || $0 == ".." }) else { throw Failure("The GitHub folder URL is invalid") }
        return Link(owner: owner, repo: repo, branch: branch, path: path)
    }

    static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(CharacterSet(charactersIn: "-._~"))) ?? value
    }

    public static func download(_ link: String, into temporaryDirectory: URL, fetch: Fetch = urlSessionFetch,
                                isCancelled: @escaping () -> Bool = { false }) async throws -> Imported {
        let parsed = try parse(link)
        func json(_ url: String) async throws -> [String: Any] {
            if isCancelled() { throw CancellationError() }
            guard let target = URL(string: url) else { throw Failure("GitHub returned an invalid response") }
            let data = try await fetch(target, maxListingBytes, "application/vnd.github+json")
            guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw Failure("GitHub returned an invalid response") }
            return object
        }
        let repo = "\(parsed.owner)/\(parsed.repo)"
        let api = "https://api.github.com/repos/\(repo)"
        var ref = parsed.branch
        if ref.isEmpty {
            guard let branch = try await json(api)["default_branch"] as? String else { throw Failure("Could not find the repository's default branch") }
            ref = branch
        }
        let head = try await json("\(api)/commits/\(encode(ref))")
        guard let commit = head["sha"] as? String, commit.range(of: "^[a-f0-9]{40}$", options: .regularExpression) != nil,
              var tree = ((head["commit"] as? [String: Any])?["tree"] as? [String: Any])?["sha"] as? String else {
            throw Failure("GitHub returned an invalid commit")
        }
        let folder = parsed.path.split(separator: "/").map(String.init)
        for segment in folder {
            let items = try await json("\(api)/git/trees/\(tree)")["tree"] as? [[String: Any]] ?? []
            guard let next = items.first(where: { $0["path"] as? String == segment && $0["type"] as? String == "tree" })?["sha"] as? String else {
                throw Failure("The GitHub folder was not found at commit \(commit.prefix(7))")
            }
            tree = next
        }
        let listing = try await json("\(api)/git/trees/\(tree)?recursive=1")
        if listing["truncated"] as? Bool == true { throw Failure("The GitHub folder is too large to import") }
        guard let items = listing["tree"] as? [[String: Any]] else { throw Failure("GitHub did not return a folder listing") }
        guard items.count <= maxEntries else { throw Failure("The GitHub folder has more than \(maxEntries) entries") }

        let destination = temporaryDirectory.appendingPathComponent("github_import_\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        do {
            var seen = Set<String>(), declared = 0
            var files: [(String, URL)] = []
            for item in items {
                let path = item["path"] as? String ?? ""
                let target = try WorkspacePackage.checkedDestination(root: destination, path: path)
                guard path.filter({ $0 == "/" }).count < maxDepth else { throw Failure("The GitHub folder is nested more than \(maxDepth) levels deep") }
                guard seen.insert(target.path).inserted else { throw Failure("GitHub returned a duplicate path: \(path)") }
                // Submodules and symbolic links are not workspace files.
                guard item["type"] as? String == "blob", item["mode"] as? String != "120000" else { continue }
                let size = (item["size"] as? NSNumber)?.intValue ?? 0
                declared += size
                guard size <= maxFileBytes, declared <= maxTotalBytes else { throw Failure("The GitHub folder exceeds the import size limit") }
                files.append((path, target))
            }
            guard files.contains(where: { $0.0 == "index.html" }) else { throw Failure("The selected GitHub folder must contain index.html") }
            let raw = "https://raw.githubusercontent.com/\(repo)/\(commit)/" + (folder + [""]).map(encode).joined(separator: "/")
            var written = 0
            for (path, target) in files {
                if isCancelled() { throw CancellationError() }
                let encoded = path.split(separator: "/").map { encode(String($0)) }.joined(separator: "/")
                guard let url = URL(string: raw + encoded) else { throw Failure("Invalid file path: \(path)") }
                let bytes = try await fetch(url, maxFileBytes, nil)
                written += bytes.count
                guard written <= maxTotalBytes else { throw Failure("The GitHub folder exceeds the import size limit") }
                try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
                try bytes.write(to: target)
            }
            let source = "https://github.com/\(repo)" + (parsed.branch.isEmpty ? "" : "/tree/\(parsed.branch)") + (parsed.path.isEmpty ? "" : "/\(parsed.path)")
            return Imported(directory: destination, commit: commit, source: source)
        } catch {
            try? FileManager.default.removeItem(at: destination)
            throw error
        }
    }

    /// HTTPS-only fetch with a byte limit, at most 3 redirects within GitHub hosts.
    public static let urlSessionFetch: Fetch = { url, limit, accept in
        var request = URLRequest(url: url, timeoutInterval: 120)
        request.setValue("AppApp-iOS", forHTTPHeaderField: "User-Agent")
        if let accept { request.setValue(accept, forHTTPHeaderField: "Accept") }
        let (bytes, response) = try await URLSession.shared.bytes(for: request)
        guard let http = response as? HTTPURLResponse, let host = http.url?.host,
              ["github.com", "api.github.com", "raw.githubusercontent.com", "codeload.github.com"].contains(host) else {
            throw Failure("GitHub redirected to an unexpected host")
        }
        guard http.statusCode == 200 else {
            throw Failure(http.statusCode == 404 ? "GitHub could not find that repository or folder (it must be public)"
                          : http.statusCode == 403 || http.statusCode == 429 ? "GitHub's rate limit was reached. Try again later." : "GitHub returned HTTP \(http.statusCode)")
        }
        var data = Data()
        for try await byte in bytes {
            data.append(byte)
            if data.count > limit { throw Failure("GitHub file exceeds the import size limit") }
        }
        return data
    }
}

extension SubappRepository {
    public func importGitHub(_ link: String, temporaryDirectory: URL = FileManager.default.temporaryDirectory,
                             fetch: @escaping GitHubFolderImporter.Fetch = GitHubFolderImporter.urlSessionFetch) async throws -> SubappRecord {
        let imported = try await GitHubFolderImporter.download(link, into: temporaryDirectory, fetch: fetch)
        defer { try? FileManager.default.removeItem(at: imported.directory) }
        let provenance = JSON.string(["url": imported.source, "commit": imported.commit])
        return try createImported(from: imported.directory, provenance: provenance)
    }
}
