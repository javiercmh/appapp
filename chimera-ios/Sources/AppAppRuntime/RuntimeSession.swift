import AppAppCore
import Foundation
import Security
import WebKit

/// An asynchronous host channel (`window.AppShare`, `AppSave`, `AppSpeech`, ...). It receives raw
/// JSON strings only from the owning origin's main frame and answers through `reply`.
@MainActor
public protocol RuntimeChannel: AnyObject {
    var name: String { get }
    func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void)
    /// The page was reloaded or replaced; pending work for it must not reply.
    func pageChanged(session: RuntimeSession)
}

public extension RuntimeChannel {
    func pageChanged(session: RuntimeSession) {}
}

/// Platform services the session asks for; the iOS app supplies UIKit implementations.
@MainActor
public protocol RuntimeHost: AnyObject {
    func openExternal(_ url: URL)
    func javaScriptAlert(_ message: String, completion: @escaping () -> Void)
    func javaScriptConfirm(_ message: String, completion: @escaping (Bool) -> Void)
    func javaScriptPrompt(_ message: String, defaultText: String?, completion: @escaping (String?) -> Void)
}

/// One running subapp page: the WKWebView, its hardened configuration and the bridge. Shared by
/// the editor preview and the standalone runtime, like Android's `RuntimeSession`.
@MainActor
public final class RuntimeSession: NSObject {
    public let record: SubappRecord
    public let bridge: StorageBridge
    public let log: AppLog
    public private(set) var webView: WKWebView!
    public weak var host: RuntimeHost?
    public private(set) var page = 0
    public var onPageFinished: ((RuntimeSession) -> Void)?
    public var onPageStarted: ((RuntimeSession) -> Void)?

    let grants: SubappGrants
    let token: String
    private var channels: [String: RuntimeChannel] = [:]
    private var networkAllowed: Bool

    static let promptPrefix = "\u{1}app2:"

    public init(record: SubappRecord, grants: SubappGrants, notifications: NotificationHost?, storageDirectory: URL,
                channels: [RuntimeChannel] = [], mirrorLog: ((String) -> Void)? = nil) {
        self.record = record
        self.grants = grants
        let log = AppLog(workspace: record.workspace)
        log.mirror = mirrorLog
        self.log = log
        bridge = StorageBridge(record: record, grants: grants, notifications: notifications, storageDirectory: storageDirectory,
                               log: { log.write($0) })
        token = Self.newToken()
        networkAllowed = grants.isGranted(record.id, .network)
        super.init()
        for channel in channels { self.channels[channel.name] = channel }
    }

    static func newToken() -> String {
        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        return bytes.map { String(format: "%02x", $0) }.joined()
    }

    /// Each subapp gets its own persistent website data store (localStorage, IndexedDB, cookies,
    /// caches), keyed by its stable ID, in addition to its own origin.
    public static func dataStore(for appId: String) -> WKWebsiteDataStore {
        guard let uuid = UUID(uuidString: appId) else { return .nonPersistent() }
        return WKWebsiteDataStore(forIdentifier: uuid)
    }

    /// Removes the app's website data store; call after the app was deleted and no view uses it.
    public static func removeDataStore(for appId: String) async {
        guard let uuid = UUID(uuidString: appId) else { return }
        try? await WKWebsiteDataStore.remove(forIdentifier: uuid)
    }

    /// Builds the web view. Content rules compile asynchronously, so call before `load()`.
    public func makeWebView() async -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = Self.dataStore(for: record.id)
        let handler = SubappSchemeHandler(appId: record.id, workspace: record.workspace,
                                          networkAllowed: { [networkAllowed] in networkAllowed }, log: { [log] in log.write($0) })
        configuration.setURLSchemeHandler(handler, forURLScheme: SubappOrigin.scheme)
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        #if os(iOS)
        configuration.allowsInlineMediaPlayback = true
        configuration.dataDetectorTypes = []
        #endif
        let content = configuration.userContentController
        content.addUserScript(WKUserScript(source: shimScript(), injectionTime: .atDocumentStart, forMainFrameOnly: false))
        content.add(WeakMessageHandler(self), name: "app2channel")
        content.add(WeakMessageHandler(self), name: "app2log")
        if let rules = await Self.contentRules(networkAllowed: networkAllowed) { content.add(rules) }
        let web = WKWebView(frame: .zero, configuration: configuration)
        web.navigationDelegate = self
        web.uiDelegate = self
        web.allowsBackForwardNavigationGestures = true
        #if DEBUG
        if #available(iOS 16.4, macOS 13.3, *) { web.isInspectable = true }
        #endif
        webView = web
        return web
    }

    public func load() {
        webView.load(URLRequest(url: SubappOrigin.entryURL(record.id, workspace: record.workspace)))
    }

    public func reload() {
        if webView.url?.host == SubappOrigin.host(record.id) { webView.reload() } else { load() }
    }

    // MARK: - Content rules

    private static var compiled: [Bool: WKContentRuleList] = [:]

    /// Without the Internet grant every remote load is blocked (the CSP is the second layer); with
    /// it, local and private host literals stay blocked like on Android.
    static func contentRules(networkAllowed: Bool) async -> WKContentRuleList? {
        if let cached = compiled[networkAllowed] { return cached }
        // The rule compiler supports no alternation, so every scheme and host pattern is its own rule.
        let schemes = networkAllowed ? ["https?", "wss?"] : ["https?", "wss?", "ftp"]
        let hosts = networkAllowed
            ? ["localhost[:/]", "[^/]*\\.localhost[:/]", "[^/]*\\.local[:/]", "[^/]*\\.internal[:/]", "127\\.", "10\\.", "0\\.",
               "192\\.168\\.", "169\\.254\\.", "172\\.1[6-9]\\.", "172\\.2[0-9]\\.", "172\\.3[01]\\.",
               "100\\.6[4-9]\\.", "100\\.[7-9][0-9]\\.", "100\\.1[01][0-9]\\.", "100\\.12[0-7]\\.",
               "\\[::1\\]", "\\[::\\]", "\\[fe80", "\\[f[cd]", "\\[::ffff"]
            : [""]
        let rules: [[String: Any]] = schemes.flatMap { scheme in
            hosts.map { ["trigger": ["url-filter": "^\(scheme)://\($0)"], "action": ["type": "block"]] }
        }
        guard let data = try? JSONSerialization.data(withJSONObject: rules), let text = String(data: data, encoding: .utf8) else { return nil }
        let list = try? await WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: networkAllowed ? "app2-online-v2" : "app2-offline-v2", encodedContentRuleList: text)
        if let list { compiled[networkAllowed] = list }
        return list
    }

    // MARK: - Shim

    /// Installed at document start in every frame; it activates only in documents of this app's
    /// own origin (`window.origin` is opaque in sandboxed frames), keeps the token in a closure
    /// and defines the historical synchronous objects with the same names and arity checks.
    func shimScript() -> String {
        let arity = JSON.string(StorageBridge.arity) ?? "{}"
        let names = JSON.string(Array(channels.keys).sorted()) ?? "[]"
        return """
        (function(){'use strict';
        var expected=\(JSON.quote(SubappOrigin.origin(record.id))),token=\(JSON.quote(token));
        if(window.origin!==expected||location.protocol!=='\(SubappOrigin.scheme):')return;
        var ask=window.prompt.bind(window),stringify=JSON.stringify,parse=JSON.parse,slice=Array.prototype.slice;
        var handlers=window.webkit&&window.webkit.messageHandlers;
        var logHandler=handlers&&handlers.app2log,channelHandler=handlers&&handlers.app2channel;
        var arity=\(arity),api={};
        Object.keys(arity).forEach(function(name){api[name]=function(){
        if(arguments.length!==arity[name])throw new Error('Method not found');
        var raw=ask('\(Self.promptPrefix)'+stringify({t:token,m:name,a:slice.call(arguments)}));
        var r=parse(raw);if(!r.ok)throw new Error(r.error);return r.value;};});
        Object.freeze(api);
        ['AndroidStorage','AndroidMemory','AndroidNotification'].forEach(function(n){
        Object.defineProperty(window,n,{value:api,writable:false,configurable:false,enumerable:true});});
        function send(level,args){try{logHandler.postMessage({t:token,l:level,m:slice.call(args).map(function(a){
        if(a instanceof Error)return a.stack||String(a);if(typeof a==='object'){try{return stringify(a);}catch(e){}}return String(a);}).join(' ')});}catch(e){}}
        ['log','info','warn','error','debug'].forEach(function(level){var original=console[level];
        console[level]=function(){send(level,arguments);return original.apply(console,arguments);};});
        window.addEventListener('error',function(e){send('error',[(e.message||'Error')+' ('+(e.filename||'')+':'+(e.lineno||0)+')']);});
        window.addEventListener('unhandledrejection',function(e){send('error',['Unhandled rejection: '+(e.reason&&e.reason.stack||e.reason)]);});
        if(window.top!==window)return;
        \(names).forEach(function(name){var channel={onmessage:null,postMessage:function(data){
        if(typeof data!=='string')throw new TypeError('Message must be a string');
        channelHandler.postMessage({t:token,c:name,d:data});}};
        Object.defineProperty(window,name,{value:channel,writable:false,configurable:false,enumerable:true});});
        })();
        """
    }

    func isOwnFrame(_ frame: WKFrameInfo) -> Bool {
        let origin = frame.securityOrigin
        return origin.protocol == SubappOrigin.scheme && origin.host.lowercased() == SubappOrigin.host(record.id)
    }

    // MARK: - Host to page

    /// Delivers a reply to `window.<channel>.onmessage` of the current page, if it is still `page`.
    public func send(channel: String, _ json: String, page expected: Int? = nil) {
        if let expected, expected != page { return }
        let script = "(function(){var c=window[\(JSON.quote(channel))];if(c&&typeof c.onmessage==='function')c.onmessage(new MessageEvent('message',{data:\(JSON.quote(json))}));})();"
        webView?.evaluateJavaScript(script, in: nil, in: .page) { _ in }
    }

    /// Posts a window `message` event (Android's `postWebMessage` to the page origin).
    public func broadcast(_ json: String) {
        let script = "window.dispatchEvent(new MessageEvent('message',{data:\(JSON.quote(json)),origin:location.origin}));"
        webView?.evaluateJavaScript(script, in: nil, in: .page) { _ in }
    }

    public func dispatch(event: String, detailJSON: String) {
        webView?.evaluateJavaScript("window.dispatchEvent(new CustomEvent(\(JSON.quote(event)),{detail:\(detailJSON)}));", in: nil, in: .page) { _ in }
    }

    /// Publishes system insets as `--app-inset-*` CSS pixels and fires `app2:insets`.
    public func pushInsets(top: Double, right: Double, bottom: Double, left: Double, imeVisible: Bool) {
        func px(_ v: Double) -> String { "'\(Int(v.rounded()))px'" }
        let script = "(function(s){s.setProperty('--app-inset-top',\(px(top)));s.setProperty('--app-inset-right',\(px(right)));s.setProperty('--app-inset-bottom',\(px(bottom)));s.setProperty('--app-inset-left',\(px(left)));})(document.documentElement.style);window.dispatchEvent(new CustomEvent('app2:insets',{detail:{imeVisible:\(imeVisible)}}));"
        webView?.evaluateJavaScript(script, in: nil, in: .page) { _ in }
    }

    /// Runs JavaScript in the page and returns its JSON-serializable result (tests and harness).
    public func evaluate(_ script: String) async throws -> Any? {
        try await webView.evaluateJavaScript(script)
    }

    /// Awaits a promise-valued expression in the page world.
    public func evaluateAsync(_ expression: String) async throws -> Any? {
        try await webView.callAsyncJavaScript("return await (\(expression));", arguments: [:], in: nil, contentWorld: .page)
    }

    func pageChanged() {
        page += 1
        bridge.pageStarted()
        for channel in channels.values { channel.pageChanged(session: self) }
    }
}

extension RuntimeSession: WKScriptMessageHandler {
    public func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard isOwnFrame(message.frameInfo), let body = message.body as? [String: Any],
              let supplied = body["t"] as? String, supplied == token else { return }
        switch message.name {
        case "app2log":
            let level = body["l"] as? String ?? "log"
            let text = body["m"] as? String ?? ""
            log.write(level == "error" ? "[Console Error] \(text)" : level == "warn" ? "[Console Warning] \(text)" : "[Console] \(text)")
        case "app2channel":
            guard message.frameInfo.isMainFrame, let name = body["c"] as? String, let data = body["d"] as? String,
                  let channel = channels[name] else { return }
            let current = page
            channel.receive(data, session: self) { [weak self] reply in
                self?.send(channel: name, reply, page: current)
            }
        default: break
        }
    }
}

extension RuntimeSession: WKUIDelegate {
    public func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?,
                        initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (String?) -> Void) {
        guard prompt.hasPrefix(Self.promptPrefix) else {
            if let host { host.javaScriptPrompt(prompt, defaultText: defaultText, completion: completionHandler) } else { completionHandler(nil) }
            return
        }
        guard isOwnFrame(frame), let request = JSON.object(String(prompt.dropFirst(Self.promptPrefix.count))),
              let supplied = request["t"] as? String, supplied == token,
              let method = request["m"] as? String, let args = request["a"] as? [Any] else {
            log.write("[Bridge Warning] Rejected a native bridge call from a frame without bridge access.")
            completionHandler(StorageBridge.failure("Bridge access denied"))
            return
        }
        completionHandler(bridge.call(method: method, argsJSON: JSON.string(args) ?? "[]"))
    }

    public func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String,
                        initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping () -> Void) {
        if let host { host.javaScriptAlert(message, completion: completionHandler) } else { completionHandler() }
    }

    public func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String,
                        initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (Bool) -> Void) {
        if let host { host.javaScriptConfirm(message, completion: completionHandler) } else { completionHandler(false) }
    }

    /// `window.open` and `target=_blank`: external links leave the app; nothing opens a second view.
    public func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                        for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url,
           SubappOrigin.decide(url: url, appId: record.id, mainFrame: true, userActivated: true) == .external {
            host?.openExternal(url)
        }
        return nil
    }
}

extension RuntimeSession: WKNavigationDelegate {
    public func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = action.request.url else { decisionHandler(.cancel); return }
        let mainFrame = action.targetFrame?.isMainFrame ?? true
        switch SubappOrigin.decide(url: url, appId: record.id, mainFrame: mainFrame, userActivated: action.navigationType == .linkActivated) {
        case .allow: decisionHandler(.allow)
        case .external:
            decisionHandler(.cancel)
            host?.openExternal(url)
        case .block:
            log.write("[WebView] Blocked navigation away from the app: \(url.scheme ?? "")://\(url.host ?? "")")
            decisionHandler(.cancel)
        }
    }

    public func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        pageChanged()
        onPageStarted?(self)
    }

    public func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        // A foreign document that committed anyway is replaced by the app entry.
        if let url = webView.url, url.host?.lowercased() != SubappOrigin.host(record.id), url.absoluteString != "about:blank" {
            log.write("[WebView] Left the app origin; reloading the app.")
            load()
        }
    }

    public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { onPageFinished?(self) }

    public func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        log.write("[WebView Error] Could not load the page: \(error.localizedDescription)")
    }

    public func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        log.write("[WebView Error] The page failed: \(error.localizedDescription)")
    }

    /// Renderer recovery: the content process died (memory pressure or crash), so reload.
    public func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        log.write("[WebView] The page process ended; reloading the app.")
        reload()
    }
}

/// WKUserContentController retains its handlers; this breaks the cycle with the session.
final class WeakMessageHandler: NSObject, WKScriptMessageHandler {
    weak var target: WKScriptMessageHandler?
    init(_ target: WKScriptMessageHandler) { self.target = target }
    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        target?.userContentController(controller, didReceive: message)
    }
}
