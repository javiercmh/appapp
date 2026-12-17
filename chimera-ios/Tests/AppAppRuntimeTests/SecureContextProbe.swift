import AppAppCore
import Foundation
import Testing
@testable import AppAppRuntime

@MainActor
@Suite struct SecureContextTests {
    /// Documents what the custom-scheme origin offers pages; crypto.subtle needs a secure context.
    @Test func customOriginIsSecureContext() async throws {
        let root = try temporaryDirectory()
        let app = try SubappRepository(root: root.appendingPathComponent("subapps"), starterTemplate: starterTemplate).ensureInitialized()[0]
        let session = try await launch(app, grants: SubappGrants(file: root.appendingPathComponent("g.json")), root: root)
        let probe = try await session.evaluate("JSON.stringify({secure: window.isSecureContext, subtle: !!(window.crypto && crypto.subtle), sw: 'serviceWorker' in navigator})") as? String
        print("SECURE-CONTEXT \(probe ?? "nil")")
        #expect(probe?.contains("\"secure\":true") == true)
    }
}
