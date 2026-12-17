import Foundation
import Testing
@testable import AppAppRuntime

private final class FixtureCredentials: AICredentials {
    let exposure = "custom"
    let openRouterKey: String? = nil
    let allowPaidOpenRouter = false
    let customBaseURL: String? = "https://example.invalid/v1"
    let customKey: String? = "fixture"
    let startLimitPerMinute = 2
}

private final class FixtureProvider: AIProvider {
    let id = "custom"
    let name = "Fixture"
    let connected = true
    func models() async throws -> [AIModel] { [] }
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
}
