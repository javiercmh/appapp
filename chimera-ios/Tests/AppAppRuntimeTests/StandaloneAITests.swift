import Foundation
import Testing
@testable import AppAppRuntime

private final class FixtureCredentials: AICredentials {
    let exposure = "custom"
    let openRouterKey: String? = nil
    let allowPaidOpenRouter = false
    let customBaseURL: String? = "https://example.invalid/v1"
    let customKey: String? = "fixture"
}

private final class FixtureProvider: AIProvider {
    let id = "custom"
    let name = "Fixture"
    let connected = true
    var listError: Error?
    func models() async throws -> [AIModel] {
        if let listError { throw listError }
        return []
    }
    func generate(model: String, instructions: String, input: String, effort: String?) async throws -> String {
        try await Task.sleep(nanoseconds: 1_000_000_000)
        return "finished"
    }
}

@MainActor
@Suite struct StandaloneAITests {
    @Test func expirationRetainsResultAndOnlyAffectsOwner() throws {
        let credentials = FixtureCredentials()
        let engine = AIEngine(credentials: credentials, providers: [FixtureProvider()])
        let id = try engine.start(appId: "owner", providerId: "custom", model: "fixture",
                                  instructions: "", input: "test", effort: nil, sessionId: nil)
        engine.backgroundExpired(appId: "other", id: id)
        #expect(engine.result(appId: "owner", id: id)?.done == false)
        engine.backgroundExpired(appId: "owner", id: id)
        #expect(engine.result(appId: "owner", id: id)?.error?.code == "timeout")
        #expect(try engine.acknowledge(appId: "owner", id: id))
        #expect(engine.result(appId: "owner", id: id) == nil)
    }

    @Test func aModelListWithoutAConnectionSaysSo() async throws {
        let provider = FixtureProvider()
        let engine = AIEngine(credentials: FixtureCredentials(), providers: [provider])
        for (error, code) in [(URLError.Code.cannotConnectToHost, "network"), (.notConnectedToInternet, "network"), (.timedOut, "timeout")] {
            provider.listError = URLError(error)
            do { _ = try await engine.models("custom"); Issue.record("expected a failure") }
            catch { #expect((error as? AIFailure)?.code == code) }
        }
    }

    @Test func policyRefusalsAreReportedAsRefused() throws {
        func code(_ status: Int, _ body: String, custom: Bool = false) -> String? {
            let response = HTTPURLResponse(url: URL(string: "https://example.invalid")!, statusCode: status,
                                           httpVersion: nil, headerFields: nil)!
            do {
                if custom { try CustomEndpointProvider.check(response, Data(body.utf8)) }
                else { try OpenRouterProvider.check(response, Data(body.utf8)) }
                return nil
            } catch { return (error as? AIFailure)?.code }
        }
        #expect(code(403, #"{"error":{"code":403,"metadata":{"flagged_input":"x"}}}"#) == "refused")
        #expect(code(400, #"{"error":{"code":"content_policy_violation"}}"#, custom: true) == "refused")
        #expect(code(403, #"{"error":{"code":403}}"#) == "permission")
        #expect(code(403, "not JSON", custom: true) == "authentication")
        #expect(code(200, #"{"data":[]}"#) == nil)
    }
}
