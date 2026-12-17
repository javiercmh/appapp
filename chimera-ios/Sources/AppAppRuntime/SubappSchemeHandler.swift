import AppAppCore
import Foundation
import WebKit

/// Origin and URL rules for one subapp. iOS cannot intercept `https` in WKWebView, so each app gets
/// its own custom-scheme origin `app2://<id>.app.local`, the equivalent of Android's
/// `https://<id>.app.local`: storage, cookies and the bridge are scoped to it.
public enum SubappOrigin {
    public static let scheme = "app2"
    public static func host(_ id: String) -> String { "\(id).app.local" }
    public static func origin(_ id: String) -> String { "\(scheme)://\(host(id))" }

    /// Entry document from manifest.json `main`, falling back to index.html.
    public static func entryPath(_ workspace: URL) -> String {
        let main = SubappMetadata.load(workspace: workspace).main
        let trimmed = main.hasPrefix("/") ? String(main.dropFirst()) : main
        if !trimmed.isEmpty, case .valid(_, let url) = WorkspaceFiles.resolve(root: workspace, rawPath: trimmed), WorkspaceFiles.isRegularFile(url) {
            return trimmed
        }
        return "index.html"
    }

    public static func entryURL(_ id: String, workspace: URL) -> URL {
        URL(string: "\(origin(id))/\(entryPath(workspace))")!
    }

    public enum Navigation: Equatable { case allow, external, block }

    /// Main frames may only show the subapp's own origin. A deliberate (link-activated) web, mail
    /// or phone link leaves for another app; everything else is dropped.
    public static func decide(url: URL, appId: String, mainFrame: Bool, userActivated: Bool) -> Navigation {
        let scheme = url.scheme?.lowercased()
        if url.host?.lowercased() == host(appId) { return scheme == self.scheme ? .allow : .block }
        if scheme == "about" && url.absoluteString == "about:blank" && !mainFrame { return .allow }
        if !mainFrame { return .allow }
        return userActivated && ["http", "https", "mailto", "tel"].contains(scheme ?? "") ? .external : .block
    }

    /// The same offline policy as Android, for apps without the Internet grant.
    public static func offlinePolicy(_ id: String) -> String {
        let own = "'self' \(origin(id))"
        return "default-src \(own) data: blob: 'unsafe-inline' 'unsafe-eval'; connect-src \(own) data: blob:; " +
            "frame-src \(own) data: blob:; form-action \(own); base-uri \(own); object-src 'none'"
    }

    /// Hosts a network-granted subapp must still never reach (Android's `isLocalNetworkHost`).
    public static func isLocalNetworkHost(_ raw: String?) -> Bool {
        guard var h = raw?.lowercased() else { return true }
        h = h.trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        if h.isEmpty || h == "localhost" || h.hasSuffix(".localhost") || h.hasSuffix(".local") || h.hasSuffix(".internal") { return true }
        let parts = h.split(separator: ".", omittingEmptySubsequences: false).map { Int($0) }
        if parts.count == 4, parts.allSatisfy({ $0 != nil && (0...255).contains($0!) }) {
            let a = parts[0]!, b = parts[1]!
            return a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) || (a == 172 && (16...31).contains(b)) ||
                (a == 192 && b == 168) || (a == 100 && (64...127).contains(b))
        }
        if h.contains(":") { return h == "::1" || h == "::" || h.hasPrefix("fe80") || h.hasPrefix("fc") || h.hasPrefix("fd") || h.hasPrefix("::ffff") }
        return false
    }

    static let notFoundHTML = "<!doctype html><html><body><h3>404 Not Found</h3><p>This app file does not exist.</p></body></html>"
}

/// Serves exactly one subapp's workspace on its origin: 503 while an operation holds the
/// workspace, a static 404 for missing files, and the offline CSP without the Internet grant.
public final class SubappSchemeHandler: NSObject, WKURLSchemeHandler {
    let appId: String
    let workspace: URL
    let networkAllowed: () -> Bool
    let log: (String) -> Void
    private let queue = DispatchQueue(label: "app2.scheme")
    private var stopped = Set<ObjectIdentifier>()
    private let lock = NSLock()

    public init(appId: String, workspace: URL, networkAllowed: @escaping () -> Bool, log: @escaping (String) -> Void) {
        self.appId = appId
        self.workspace = workspace
        self.networkAllowed = networkAllowed
        self.log = log
    }

    public func webView(_ webView: WKWebView, start task: WKURLSchemeTask) {
        let request = task.request
        let key = ObjectIdentifier(task)
        queue.async { [self] in
            let (status, mime, body) = respond(to: request.url)
            var headers = ["Content-Type": mime.hasPrefix("text/") || mime == "application/json" ? "\(mime); charset=utf-8" : mime,
                           "Content-Length": String(body.count), "Cache-Control": "no-cache"]
            if !networkAllowed() { headers["Content-Security-Policy"] = SubappOrigin.offlinePolicy(appId) }
            let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)!
            DispatchQueue.main.async { [self] in
                lock.lock(); let cancelled = stopped.remove(key) != nil; lock.unlock()
                if cancelled { return }
                task.didReceive(response)
                task.didReceive(body)
                task.didFinish()
            }
        }
    }

    public func webView(_ webView: WKWebView, stop task: WKURLSchemeTask) {
        lock.lock(); stopped.insert(ObjectIdentifier(task)); lock.unlock()
    }

    func respond(to url: URL?) -> (Int, String, Data) {
        guard let url, url.host?.lowercased() == SubappOrigin.host(appId) else {
            return (404, "text/html", Data(SubappOrigin.notFoundHTML.utf8))
        }
        if WorkspaceOperations.shared.isBusy(workspace) { return (503, "text/plain", Data("Workspace operation in progress".utf8)) }
        var path = url.path.removingPercentEncoding ?? url.path
        if path.hasPrefix("/") { path.removeFirst() }
        if path.isEmpty { path = SubappOrigin.entryPath(workspace) }
        guard case .valid(let relative, let file) = WorkspaceFiles.resolve(root: workspace, rawPath: path),
              WorkspaceFiles.isRegularFile(file), let data = try? Data(contentsOf: file) else {
            log("[WebView Error] Workspace file not found: \(path)")
            return (404, "text/html", Data(SubappOrigin.notFoundHTML.utf8))
        }
        return (200, WorkspaceFiles.mimeType(relative), data)
    }
}
