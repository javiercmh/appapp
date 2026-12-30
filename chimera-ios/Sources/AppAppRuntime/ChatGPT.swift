import CommonCrypto
import Foundation
import Security

/// OpenAI ChatGPT OAuth constants and stored credential snapshot.
public enum ChatGPTAuthConfig {
    public static let issuer = "https://auth.openai.com"
    public static let authorize = "\(issuer)/api/accounts/authorize"
    public static let token = "\(issuer)/api/accounts/oauth/token"
    public static let discovery = "\(issuer)/.well-known/openid-configuration"
    public static let resource = "https://api.openai.com/v1"
    public static let dynamicClient = "dynamic_agent_client"
    public static let planScope = "chatgpt.tokens.use.direct"
    public static let scopes = ["openid", "profile", "email", "offline_access", "resource.invoke", planScope]
}

public struct ChatGPTIdentity: Codable, Equatable, Sendable {
    public let issuer: String
    public let subject: String
    public let email: String?
}

public struct ChatGPTTokens: Codable, Equatable, Sendable {
    public let accessToken: String
    public let refreshToken: String?
    public let idToken: String
    public let expiresAtMillis: Int64
    public let scopes: [String]

    public var canInfer: Bool { scopes.contains(ChatGPTAuthConfig.planScope) }
}

public struct ChatGPTAccount: Codable, Equatable, Sendable {
    public let hostId: String
    public let clientId: String
    public let identity: ChatGPTIdentity
    public var tokens: ChatGPTTokens?

    public var canInfer: Bool { tokens?.canInfer == true }
    public var signedIn: Bool { tokens != nil }
}

public enum ChatGPTCallbackResult: Equatable, Sendable {
    case success(code: String, clientId: String)
    case denied(String)
}

/// One PKCE OAuth authorization attempt against OpenAI.
public struct ChatGPTOAuthAttempt: Sendable {
    public let redirectURI: String
    public let hostId: String
    public let existing: ChatGPTAccount?
    public let state: String
    public let nonce: String
    public let verifier: String
    public let agentName: String
    private let requestedClientId: String

    public init(redirectURI: String, hostId: String, existing: ChatGPTAccount? = nil,
                state: String = ChatGPTOAuthAttempt.randomValue(),
                nonce: String = ChatGPTOAuthAttempt.randomValue(),
                verifier: String = ChatGPTOAuthAttempt.randomValue(),
                agentName: String = "AppApp") {
        self.redirectURI = redirectURI
        self.hostId = hostId
        self.existing = existing
        self.state = state
        self.nonce = nonce
        self.verifier = verifier
        self.agentName = agentName
        self.requestedClientId = existing?.clientId ?? ChatGPTAuthConfig.dynamicClient
    }

    public var challenge: String {
        let data = Data(verifier.utf8)
        var digest = [UInt8](repeating: 0, count: Int(CC_SHA256_DIGEST_LENGTH))
        data.withUnsafeBytes { _ = CC_SHA256($0.baseAddress, CC_LONG(data.count), &digest) }
        return Self.base64URL(Data(digest))
    }

    public func authorizationURL() -> URL {
        var items: [URLQueryItem] = [
            .init(name: "client_id", value: requestedClientId),
            .init(name: "ext_agent_host_id", value: hostId),
            .init(name: "response_type", value: "code"),
            .init(name: "redirect_uri", value: redirectURI),
            .init(name: "scope", value: ChatGPTAuthConfig.scopes.joined(separator: " ")),
            .init(name: "resource", value: ChatGPTAuthConfig.resource),
            .init(name: "state", value: state),
            .init(name: "nonce", value: nonce),
            .init(name: "code_challenge_method", value: "S256"),
            .init(name: "code_challenge", value: challenge),
        ]
        if requestedClientId == ChatGPTAuthConfig.dynamicClient {
            items.append(.init(name: "agent_name_hint", value: agentName))
        }
        if let idToken = existing?.tokens?.idToken {
            items.append(.init(name: "id_token_hint", value: idToken))
        }
        if let email = existing?.identity.email {
            items.append(.init(name: "login_hint", value: email))
        }
        var components = URLComponents(string: ChatGPTAuthConfig.authorize)!
        components.queryItems = items
        return components.url!
    }

    public func validateCallback(_ target: String) throws -> ChatGPTCallbackResult {
        let invalid = AIFailure("authentication", "The sign-in callback was invalid. Please restart sign-in.")
        guard target.hasPrefix("/auth/callback"),
              let components = URLComponents(string: target),
              components.scheme == nil, components.host == nil,
              components.path == "/auth/callback", components.fragment == nil else {
            throw invalid
        }
        var values: [String: String] = [:]
        for item in components.queryItems ?? [] {
            guard values[item.name] == nil else { throw invalid }
            values[item.name] = item.value ?? ""
        }
        guard let returnedState = values["state"], Self.constantTimeEqual(state, returnedState) else { throw invalid }
        if let error = values["error"] {
            return .denied(error == "access_denied"
                           ? "Sign-in was declined. Try again when ready."
                           : "ChatGPT could not complete sign-in. Please try again.")
        }
        guard let code = values["code"], !code.isEmpty else { throw invalid }
        let clientId = values["client_id"] ?? (requestedClientId == ChatGPTAuthConfig.dynamicClient ? nil : requestedClientId)
        guard let clientId, !clientId.isEmpty, clientId != ChatGPTAuthConfig.dynamicClient else { throw invalid }
        if requestedClientId != ChatGPTAuthConfig.dynamicClient && clientId != requestedClientId { throw invalid }
        return .success(code: code, clientId: clientId)
    }

    public static func randomValue() -> String {
        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        return base64URL(Data(bytes))
    }

    static func base64URL(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func decodeBase64URL(_ text: String) -> Data? {
        var s = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while s.count % 4 != 0 { s.append("=") }
        return Data(base64Encoded: s)
    }

    static func constantTimeEqual(_ a: String, _ b: String) -> Bool {
        let ab = Array(a.utf8), bb = Array(b.utf8)
        guard ab.count == bb.count else { return false }
        var diff: UInt8 = 0
        for (x, y) in zip(ab, bb) { diff |= x ^ y }
        return diff == 0
    }
}

/// Validates OpenAI RS256 ID tokens against a JWKS dictionary using Security.framework.
public struct ChatGPTIdTokenValidator {
    let nowMillis: () -> Int64

    public init(nowMillis: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
        self.nowMillis = nowMillis
    }

    public func validate(token: String, clientId: String, nonce: String?, jwks: [String: Any]) throws -> ChatGPTIdentity {
        let invalid = AIFailure("authentication", "The ChatGPT identity token could not be verified. Please restart sign-in.")
        let parts = token.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 3,
              let headerData = ChatGPTOAuthAttempt.decodeBase64URL(parts[0]),
              let payloadData = ChatGPTOAuthAttempt.decodeBase64URL(parts[1]),
              let signature = ChatGPTOAuthAttempt.decodeBase64URL(parts[2]),
              let header = (try? JSONSerialization.jsonObject(with: headerData)) as? [String: Any],
              let claims = (try? JSONSerialization.jsonObject(with: payloadData)) as? [String: Any] else {
            throw invalid
        }
        guard header["alg"] as? String == "RS256",
              (header["crit"] as? [Any])?.isEmpty != false,
              let kid = header["kid"] as? String, !kid.isEmpty,
              let keys = jwks["keys"] as? [[String: Any]],
              let jwk = keys.first(where: { ($0["kid"] as? String) == kid }),
              jwk["kty"] as? String == "RSA",
              (jwk["use"] as? String).map({ $0 == "sig" }) ?? true,
              (jwk["alg"] as? String).map({ $0 == "RS256" }) ?? true,
              let nStr = jwk["n"] as? String, let eStr = jwk["e"] as? String,
              let nData = ChatGPTOAuthAttempt.decodeBase64URL(nStr),
              let eData = ChatGPTOAuthAttempt.decodeBase64URL(eStr),
              let pubKey = Self.rsaPublicKey(modulus: nData, exponent: eData) else {
            throw invalid
        }
        let signedInput = Data("\(parts[0]).\(parts[1])".utf8)
        var error: Unmanaged<CFError>?
        guard SecKeyVerifySignature(pubKey, .rsaSignatureMessagePKCS1v15SHA256,
                                    signedInput as CFData, signature as CFData, &error) else {
            throw invalid
        }
        guard claims["iss"] as? String == ChatGPTAuthConfig.issuer else { throw invalid }
        let audiences: [String]
        if let aud = claims["aud"] as? String { audiences = [aud] }
        else if let auds = claims["aud"] as? [String] { audiences = auds }
        else { throw invalid }
        guard audiences.contains(clientId) else { throw invalid }
        let azp = claims["azp"] as? String
        if audiences.count > 1 || azp != nil { guard azp == clientId else { throw invalid } }

        let now = nowMillis()
        guard let exp = (claims["exp"] as? NSNumber)?.int64Value, exp * 1000 > now,
              let iat = (claims["iat"] as? NSNumber)?.int64Value, iat * 1000 <= now + 60_000 else {
            throw invalid
        }
        if let nbf = (claims["nbf"] as? NSNumber)?.int64Value {
            guard nbf * 1000 <= now + 60_000 else { throw invalid }
        }
        if let nonce {
            guard let claimNonce = claims["nonce"] as? String,
                  ChatGPTOAuthAttempt.constantTimeEqual(nonce, claimNonce) else { throw invalid }
        }
        guard let subject = claims["sub"] as? String, !subject.isEmpty else { throw invalid }
        return ChatGPTIdentity(issuer: ChatGPTAuthConfig.issuer, subject: subject, email: claims["email"] as? String)
    }

    /// Encodes RSA (modulus, exponent) as PKCS#1 RSAPublicKey DER for `SecKeyCreateWithData`.
    static func rsaPublicKey(modulus: Data, exponent: Data) -> SecKey? {
        func derInteger(_ raw: Data) -> Data {
            var bytes = raw
            while bytes.count > 1 && bytes.first == 0 { bytes.removeFirst() }
            if let first = bytes.first, first & 0x80 != 0 { bytes.insert(0, at: 0) }
            return Data([0x02]) + derLength(bytes.count) + bytes
        }
        func derLength(_ count: Int) -> Data {
            if count < 0x80 { return Data([UInt8(count)]) }
            var lengthBytes: [UInt8] = []
            var value = count
            while value > 0 { lengthBytes.insert(UInt8(value & 0xFF), at: 0); value >>= 8 }
            return Data([0x80 | UInt8(lengthBytes.count)] + lengthBytes)
        }
        let seq = derInteger(modulus) + derInteger(exponent)
        let der = Data([0x30]) + derLength(seq.count) + seq
        let attrs: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeRSA,
            kSecAttrKeyClass as String: kSecAttrKeyClassPublic,
        ]
        return SecKeyCreateWithData(der as CFData, attrs as CFDictionary, nil)
    }
}

/// Minimal loopback HTTP server on `127.0.0.1:0` that receives the OAuth redirect callback.
public final class ChatGPTLoopbackServer: @unchecked Sendable {
    private let fd: Int32
    private let lock = NSLock()
    private var closed = false
    public let port: UInt16
    public let appName: String
    public var redirectURI: String { "http://127.0.0.1:\(port)/auth/callback" }

    public init(appName: String = "AppApp") throws {
        self.appName = appName
        let sock = socket(AF_INET, SOCK_STREAM, 0)
        guard sock >= 0 else { throw AIFailure("service", "Could not start the local sign-in listener.") }
        var reuse: Int32 = 1
        setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(sock, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0, listen(sock, 8) == 0 else {
            Darwin.close(sock)
            throw AIFailure("service", "Could not bind the local sign-in listener.")
        }
        var assigned = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let named = withUnsafeMutablePointer(to: &assigned) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(sock, $0, &len) }
        }
        guard named == 0 else {
            Darwin.close(sock)
            throw AIFailure("service", "Could not read the local sign-in port.")
        }
        self.fd = sock
        self.port = UInt16(bigEndian: assigned.sin_port)
    }

    deinit { close() }

    public func close() {
        lock.lock()
        let shouldClose = !closed
        closed = true
        lock.unlock()
        if shouldClose {
            Darwin.shutdown(fd, SHUT_RDWR)
            Darwin.close(fd)
        }
    }

    public func awaitCallback(attempt: ChatGPTOAuthAttempt, timeoutSeconds: TimeInterval = 600) async throws -> ChatGPTCallbackResult {
        try await withTaskCancellationHandler {
            try await Task.detached(priority: .userInitiated) { [self] in
                defer { self.close() }
                let deadline = Date().addingTimeInterval(timeoutSeconds)
                while Date() < deadline {
                    try Task.checkCancellation()
                    var pfd = pollfd(fd: self.fd, events: Int16(POLLIN), revents: 0)
                    let ready = poll(&pfd, 1, 250)
                    if ready <= 0 {
                        if ready < 0 && errno != EINTR { break }
                        continue
                    }
                    let client = accept(self.fd, nil, nil)
                    if client < 0 { continue }
                    defer { Darwin.close(client) }
                    var tv = timeval(tv_sec: 1, tv_usec: 0)
                    setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                    var header = Data()
                    var byte: UInt8 = 0
                    while header.count < 32_768 {
                        let n = recv(client, &byte, 1, 0)
                        if n <= 0 { break }
                        header.append(byte)
                        if header.count >= 4 && header.suffix(4) == Data("\r\n\r\n".utf8) { break }
                    }
                    guard header.suffix(4) == Data("\r\n\r\n".utf8),
                          let text = String(data: header, encoding: .utf8),
                          let firstLine = text.components(separatedBy: "\r\n").first else {
                        self.reply(client, accepted: false)
                        continue
                    }
                    let parts = firstLine.split(separator: " ").map(String.init)
                    guard parts.count == 3, parts[0] == "GET" else {
                        self.reply(client, accepted: false)
                        continue
                    }
                    do {
                        let result = try attempt.validateCallback(parts[1])
                        self.reply(client, accepted: true)
                        return result
                    } catch {
                        self.reply(client, accepted: false)
                    }
                }
                throw AIFailure("timeout", "Sign-in timed out. Return to \(self.appName) and try again.")
            }.value
        } onCancel: { [self] in
            self.close()
        }
    }

    private func reply(_ client: Int32, accepted: Bool) {
        let safeName = appName
            .replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
            .replacingOccurrences(of: "\"", with: "&quot;")
        let body = accepted
            ? "<!doctype html><html lang=\"en\"><meta name=\"viewport\" content=\"width=device-width\"><title>\(safeName)</title><h1>Return to \(safeName)</h1><p>The browser step is complete. You can close this page.</p></html>"
            : "Invalid request."
        let bodyData = Data(body.utf8)
        let response = "HTTP/1.1 \(accepted ? "200 OK" : "400 Bad Request")\r\n"
            + "Content-Type: text/html; charset=utf-8\r\n"
            + "Content-Length: \(bodyData.count)\r\n"
            + "Cache-Control: no-store\r\n"
            + "Content-Security-Policy: default-src 'none'\r\n"
            + "Referrer-Policy: no-referrer\r\n"
            + "Connection: close\r\n\r\n"
        let full = Data(response.utf8) + bodyData
        full.withUnsafeBytes { ptr in
            guard let base = ptr.baseAddress else { return }
            var sent = 0
            while sent < full.count {
                let n = Darwin.send(client, base.advanced(by: sent), full.count - sent, 0)
                if n <= 0 { break }
                sent += n
            }
        }
    }
}

/// Parses OpenAI Responses API Server-Sent Events into completed output text.
public enum SseTextParser {
    private static let parsedEvents: Set<String> = [
        "response.output_text.delta", "response.refusal.done", "response.failed", "error", "response.incomplete",
    ]

    public static func parse(_ text: String, maxOutputUnits: Int = AIEngine.maxOutputUnits) throws -> String {
        var output = ""
        var dataLines: [String] = []
        var eventName: String?
        var completed = false

        func dispatch() throws -> Bool {
            let name = eventName
            eventName = nil
            guard !dataLines.isEmpty else { return false }
            let payload = dataLines.joined(separator: "\n")
            dataLines.removeAll(keepingCapacity: true)
            if name == "response.completed" { completed = true; return true }
            if let name, !parsedEvents.contains(name) { return false }
            guard let json = (try? JSONSerialization.jsonObject(with: Data(payload.utf8))) as? [String: Any] else {
                throw AIFailure("invalid_response", "An inference stream event was not valid JSON. Please try again.")
            }
            switch json["type"] as? String {
            case "response.output_text.delta":
                guard let delta = json["delta"] as? String else {
                    throw AIFailure("invalid_response", "ChatGPT sent something that is not a valid answer.")
                }
                if output.utf16.count + delta.utf16.count > maxOutputUnits {
                    throw AIFailure("response_too_large", "The answer is longer than this device accepts.")
                }
                output += delta
            case "response.completed":
                completed = true
                return true
            case "response.failed", "error":
                let errorObj = ((json["response"] as? [String: Any])?["error"] as? [String: Any])
                    ?? (json["error"] as? [String: Any]) ?? json
                let code = errorObj["code"] as? String ?? ""
                if code.hasSuffix("_policy") || code.hasSuffix("policy_violation") {
                    throw AIRefusal.failure("ChatGPT")
                }
                throw AIFailure("invalid_request", "ChatGPT could not complete the request.")
            case "response.refusal.done":
                throw AIRefusal.failure("ChatGPT")
            case "response.incomplete":
                let reason = ((json["response"] as? [String: Any])?["incomplete_details"] as? [String: Any])?["reason"] as? String
                    ?? (json["incomplete_details"] as? [String: Any])?["reason"] as? String
                if reason == "content_filter" { throw AIRefusal.failure("ChatGPT") }
                throw AIFailure("incomplete", "The answer was cut off at the model's output limit.")
            default:
                break
            }
            return false
        }

        for rawLine in text.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline) {
            let line = rawLine.hasSuffix("\r") ? String(rawLine.dropLast()) : String(rawLine)
            if line.isEmpty {
                if try dispatch() { break }
                continue
            }
            if line.hasPrefix(":") { continue }
            let parts = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
            let field = String(parts[0])
            var value = parts.count > 1 ? String(parts[1]) : ""
            if value.hasPrefix(" ") { value.removeFirst() }
            switch field {
            case "data": dataLines.append(value)
            case "event": eventName = value
            default: break
            }
        }
        if !completed { _ = try dispatch() }
        guard completed else {
            throw AIFailure("network", "The response stream ended before completion. Please try again.")
        }
        guard !output.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw AIFailure("invalid_response", "The inference completed without text output. Please try another available model.")
        }
        return output
    }
}

/// Persists the signed-in ChatGPT account (in Keychain).
public protocol ChatGPTAccountStore: AnyObject {
    var chatGPTAccount: ChatGPTAccount? { get }
    @discardableResult func saveChatGPTAccount(_ account: ChatGPTAccount?) -> Bool
}

/// OpenAI ChatGPT provider: OAuth PKCE token exchange/refresh/revocation + Responses API.
public final class ChatGPTProvider: AIProvider {
    public let id = "chatgpt"
    public let name = "ChatGPT"
    let store: ChatGPTAccountStore
    let session: URLSession
    let validator: ChatGPTIdTokenValidator
    private var cachedModels: [AIModel] = []
    private static let allowedEfforts = ["none", "minimal", "low", "medium", "high", "xhigh", "max"]

    public init(store: ChatGPTAccountStore, session: URLSession = .shared,
                validator: ChatGPTIdTokenValidator = ChatGPTIdTokenValidator()) {
        self.store = store
        self.session = session
        self.validator = validator
    }

    public var account: ChatGPTAccount? { store.chatGPTAccount }
    public var connected: Bool { account?.canInfer == true }

    public var status: String {
        guard let account else { return "not_connected" }
        if account.canInfer { return "connected" }
        if account.signedIn { return "unavailable" }
        return "signin_required"
    }

    // MARK: - OAuth exchange, refresh, revoke

    public func exchange(attempt: ChatGPTOAuthAttempt, code: String, clientId: String) async throws -> ChatGPTAccount {
        let grant = try await tokenRequest([
            ("grant_type", "authorization_code"),
            ("client_id", clientId),
            ("code", code),
            ("code_verifier", attempt.verifier),
            ("redirect_uri", attempt.redirectURI),
            ("resource", ChatGPTAuthConfig.resource),
        ])
        guard let idToken = grant.idToken else {
            throw AIFailure("authentication", "OpenAI did not return an identity token. Please restart sign-in.")
        }
        let jwks = try await fetchJWKS()
        let identity = try validator.validate(token: idToken, clientId: clientId, nonce: attempt.nonce, jwks: jwks)
        let tokens = ChatGPTTokens(
            accessToken: grant.accessToken,
            refreshToken: grant.refreshToken,
            idToken: idToken,
            expiresAtMillis: Int64(Date().timeIntervalSince1970 * 1000) + grant.expiresIn * 1000,
            scopes: grant.scopes
        )
        let account = ChatGPTAccount(hostId: attempt.hostId, clientId: clientId, identity: identity, tokens: tokens)
        guard store.saveChatGPTAccount(account) else {
            throw AIFailure("service", "Couldn’t save the ChatGPT session on this device.")
        }
        cachedModels = []
        return account
    }

    public func signOut() async {
        if let account = store.chatGPTAccount, let refresh = account.tokens?.refreshToken {
            try? await revoke(refreshToken: refresh, clientId: account.clientId)
        }
        cachedModels = []
        _ = store.saveChatGPTAccount(nil)
    }

    private func validAccessToken() async throws -> String {
        guard var current = store.chatGPTAccount, let tokens = current.tokens else {
            throw AIFailure("authentication", "Sign in with ChatGPT in this app’s settings.")
        }
        guard tokens.canInfer else {
            throw AIFailure("permission", "ChatGPT plan usage is not enabled for this account. Review permissions and sign in again.")
        }
        let nowMillis = Int64(Date().timeIntervalSince1970 * 1000)
        if tokens.expiresAtMillis > nowMillis + 60_000 { return tokens.accessToken }

        guard let refreshToken = tokens.refreshToken, !refreshToken.isEmpty else {
            current.tokens = nil
            _ = store.saveChatGPTAccount(current)
            throw AIFailure("authentication", "Your ChatGPT session expired. Sign in again.")
        }
        do {
            let grant = try await tokenRequest([
                ("grant_type", "refresh_token"),
                ("client_id", current.clientId),
                ("refresh_token", refreshToken),
                ("resource", ChatGPTAuthConfig.resource),
            ])
            let idToken = grant.idToken ?? tokens.idToken
            if let newId = grant.idToken {
                let jwks = try await fetchJWKS()
                let identity = try validator.validate(token: newId, clientId: current.clientId, nonce: nil, jwks: jwks)
                guard identity.issuer == current.identity.issuer, identity.subject == current.identity.subject else {
                    throw AIFailure("authentication", "The renewed session did not match your saved account. Sign in again.")
                }
            }
            let renewed = ChatGPTTokens(
                accessToken: grant.accessToken,
                refreshToken: grant.refreshToken ?? tokens.refreshToken,
                idToken: idToken,
                expiresAtMillis: Int64(Date().timeIntervalSince1970 * 1000) + grant.expiresIn * 1000,
                scopes: grant.scopes.isEmpty ? tokens.scopes : grant.scopes
            )
            current.tokens = renewed
            _ = store.saveChatGPTAccount(current)
            return renewed.accessToken
        } catch let failure as AIFailure where failure.code == "authentication" {
            current.tokens = nil
            _ = store.saveChatGPTAccount(current)
            throw failure
        }
    }

    private struct TokenGrant {
        let accessToken: String
        let refreshToken: String?
        let idToken: String?
        let expiresIn: Int64
        let scopes: [String]
    }

    private func tokenRequest(_ fields: [(String, String)]) async throws -> TokenGrant {
        var request = URLRequest(url: URL(string: ChatGPTAuthConfig.token)!)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.timeoutInterval = 60
        var components = URLComponents()
        components.queryItems = fields.map { URLQueryItem(name: $0.0, value: $0.1) }
        request.httpBody = Data((components.percentEncodedQuery ?? "").utf8)
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data)
        guard let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              (object["token_type"] as? String)?.lowercased() == "bearer",
              let access = object["access_token"] as? String, !access.isEmpty,
              let expiry = (object["expires_in"] as? NSNumber)?.int64Value, (1...2_592_000).contains(expiry) else {
            throw AIFailure("authentication", "OpenAI returned an incomplete authentication response.")
        }
        let scopes = (object["scope"] as? String)?.split(separator: " ").map(String.init) ?? []
        return TokenGrant(accessToken: access, refreshToken: object["refresh_token"] as? String,
                          idToken: object["id_token"] as? String, expiresIn: expiry, scopes: scopes)
    }

    private func discovery() async throws -> [String: Any] {
        let (data, response) = try await session.data(from: URL(string: ChatGPTAuthConfig.discovery)!)
        try Self.check(response, data)
        guard let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              object["issuer"] as? String == ChatGPTAuthConfig.issuer else {
            throw AIFailure("authentication", "The OpenAI issuer could not be verified.")
        }
        return object
    }

    private func trustedEndpoint(_ raw: String?) throws -> URL {
        guard let raw, let url = URL(string: raw),
              url.scheme?.lowercased() == "https", url.host == "auth.openai.com",
              url.port == nil || url.port == 443, url.user == nil, url.password == nil else {
            throw AIFailure("authentication", "OpenAI endpoint could not be verified.")
        }
        return url
    }

    private func fetchJWKS() async throws -> [String: Any] {
        let url = try trustedEndpoint(try await discovery()["jwks_uri"] as? String)
        let (data, response) = try await session.data(from: url)
        try Self.check(response, data)
        guard let jwks = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw AIFailure("authentication", "OpenAI signing keys could not be validated. Please try again.")
        }
        return jwks
    }

    private func revoke(refreshToken: String, clientId: String) async throws {
        let url = try trustedEndpoint(try await discovery()["revocation_endpoint"] as? String)
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var components = URLComponents()
        components.queryItems = [
            URLQueryItem(name: "token", value: refreshToken),
            URLQueryItem(name: "token_type_hint", value: "refresh_token"),
            URLQueryItem(name: "client_id", value: clientId),
        ]
        request.httpBody = Data((components.percentEncodedQuery ?? "").utf8)
        _ = try await session.data(for: request)
    }

    // MARK: - Models & Responses inference

    public func models() async throws -> [AIModel] {
        let token = try await validAccessToken()
        var request = URLRequest(url: URL(string: "\(ChatGPTAuthConfig.resource)/models")!)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.timeoutInterval = 60
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data)
        let parsed = try Self.parseModels(data)
        cachedModels = parsed
        return parsed
    }

    static func parseModels(_ data: Data) throws -> [AIModel] {
        guard let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let rows = object["models"] as? [[String: Any]] else {
            throw AIFailure("invalid_response", "ChatGPT sent an unexpected model list.")
        }
        let models = rows.compactMap { row -> AIModel? in
            guard row["visibility"] as? String == "list",
                  let slug = row["slug"] as? String, !slug.isEmpty,
                  let display = row["display_name"] as? String, !display.isEmpty else { return nil }
            return AIModel(id: slug, name: display, reasoningLevels: reasoningLevels(row, slug: slug), images: true)
        }
        guard !models.isEmpty else {
            throw AIFailure("permission", "No available models were returned for this account.")
        }
        return models
    }

    static func reasoningLevels(_ row: [String: Any], slug: String) -> [String] {
        if let advertised = row["supported_reasoning_levels"] as? [Any] {
            var seen = Set<String>()
            return advertised.compactMap { item -> String? in
                let value = (item as? [String: Any])?["effort"] as? String ?? (item as? String)
                guard let value, allowedEfforts.contains(value), seen.insert(value).inserted else { return nil }
                return value
            }
        }
        return ["gpt-5", "gpt-6", "o1", "o3", "o4"].contains { slug.hasPrefix($0) } ? ["low", "medium", "high"] : []
    }

    public func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage] = []) async throws -> String {
        let token = try await validAccessToken()
        let catalog = cachedModels.isEmpty ? (try await models()) : cachedModels
        guard let selected = catalog.first(where: { $0.id == model }) else {
            throw AIFailure("invalid_request", "Choose a model from the current ChatGPT model list.")
        }
        let userContent: Any
        if images.isEmpty {
            userContent = input
        } else {
            var parts: [[String: Any]] = []
            if !input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                parts.append(["type": "input_text", "text": input])
            }
            for image in images {
                parts.append(["type": "input_image", "image_url": image.dataURL])
            }
            userContent = parts
        }
        var body: [String: Any] = [
            "model": model,
            "input": [["role": "user", "content": userContent]],
            "instructions": instructions,
            "store": false,
            "stream": true,
        ]
        if let effort, selected.reasoningLevels.contains(effort), Self.allowedEfforts.contains(effort) {
            body["reasoning"] = ["effort": effort]
        }
        var request = URLRequest(url: URL(string: "\(ChatGPTAuthConfig.resource)/responses")!)
        request.httpMethod = "POST"
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        request.timeoutInterval = 600
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await session.data(for: request)
        try Self.check(response, data)
        guard let text = String(data: data, encoding: .utf8) else {
            throw AIFailure("invalid_response", "ChatGPT sent something that is not a valid answer.")
        }
        return try SseTextParser.parse(text)
    }

    static func check(_ response: URLResponse, _ data: Data) throws {
        guard let status = (response as? HTTPURLResponse)?.statusCode else { throw AIFailure("network", "No response from ChatGPT.") }
        switch status {
        case 200..<300: return
        case _ where AIRefusal.matches(data): throw AIRefusal.failure("ChatGPT")
        case 401: throw AIFailure("authentication", "Your ChatGPT session expired. Sign in again.")
        case 403: throw AIFailure("permission", "ChatGPT does not permit this request. Review your account permissions.")
        case 429: throw AIFailure("usage_limit", "ChatGPT usage or rate limit reached. Try again later.")
        case 400, 404, 422: throw AIFailure("invalid_request", "ChatGPT could not accept this model or request.")
        default: throw AIFailure("service", "ChatGPT could not complete the request. Try again later.")
        }
    }
}
