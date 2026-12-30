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
    func generate(model: String, instructions: String, input: String, effort: String?, images: [AIImage]) async throws -> String {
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

    @Test func geminiParsesModelsFiltersNonChatAndMapsErrors() throws {
        let json = #"{"data":[{"id":"models/gemini-2.5-pro"},{"id":"models/gemini-2.5-flash-image"},{"id":"models/text-embedding-004"},{"id":"models/gemini-2.0-flash"}]}"#
        let models = try GeminiProvider.parseModels(Data(json.utf8))
        #expect(models.map(\.id) == ["gemini-2.5-pro", "gemini-2.5-flash-image", "gemini-2.0-flash"])
        #expect(models[0].reasoningLevels == ["low", "medium", "high"])
        #expect(models[0].images == true)
        #expect(models[1].reasoningLevels.isEmpty)
        #expect(models[2].reasoningLevels.isEmpty)

        let badReq = HTTPURLResponse(url: URL(string: "https://example.invalid")!, statusCode: 400, httpVersion: nil, headerFields: nil)!
        do { try GeminiProvider.check(badReq, Data(), verifying: true); Issue.record("expected auth error") }
        catch { #expect((error as? AIFailure)?.code == "authentication") }
        do { try GeminiProvider.check(badReq, Data(), verifying: false); Issue.record("expected invalid_request") }
        catch { #expect((error as? AIFailure)?.code == "invalid_request") }
    }

    @Test func claudeParsesModelsBodyAndText() throws {
        let rows: [[String: Any]] = [[
            "id": "claude-sonnet-5-5",
            "display_name": "Claude Sonnet 5.5",
            "capabilities": ["effort": ["supported": true, "low": ["supported": true], "high": ["supported": true]]],
        ]]
        let models = try ClaudeProvider.parseModels(rows)
        #expect(models.count == 1)
        #expect(models[0].id == "claude-sonnet-5-5")
        #expect(models[0].name == "Claude Sonnet 5.5")
        #expect(models[0].reasoningLevels == ["low", "high"])
        #expect(models[0].images == true)

        let img = AIImage(mimeType: "image/png", base64: Data([0x89, 0x50, 0x4E, 0x47, 0x00]).base64EncodedString())
        let body = ClaudeProvider.body(model: "claude-sonnet-5-5", instructions: "Be brief", input: "Read this", effort: "high", fallback: true, images: [img])
        #expect(body["system"] as? String == "Be brief")
        #expect(body["fallbacks"] as? String == "default")
        #expect((body["output_config"] as? [String: String])?["effort"] == "high")

        let reply = #"{"stop_reason":"end_turn","content":[{"type":"thinking","thinking":"hmm"},{"type":"text","text":"Hello"}]}"#
        #expect(try ClaudeProvider.parseText(Data(reply.utf8)) == "Hello")

        let refused = #"{"stop_reason":"refusal","content":[]}"#
        do { _ = try ClaudeProvider.parseText(Data(refused.utf8)); Issue.record("expected refusal") }
        catch { #expect((error as? AIFailure)?.code == "refused") }
    }

    @Test func aiImagesValidateTypesAndMagicBytes() throws {
        let png = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A]).base64EncodedString()
        let parsed = try AIImage.parse([["mimeType": "image/png", "data": png]])
        #expect(parsed.count == 1)
        #expect(parsed[0].dataURL == "data:image/png;base64,\(png)")

        do { _ = try AIImage.parse([["mimeType": "image/jpeg", "data": png]]); Issue.record("expected magic mismatch") }
        catch { #expect((error as? AIFailure)?.code == "invalid_request") }

        do { _ = try AIImage.parse([["mimeType": "image/gif", "data": png]]); Issue.record("expected unsupported mime") }
        catch { #expect((error as? AIFailure)?.code == "invalid_request") }
    }

    @Test func chatGPTOAuthAttemptAndLoopbackCallbackWork() async throws {
        let server = try ChatGPTLoopbackServer(appName: "LingoMage")
        let attempt = ChatGPTOAuthAttempt(redirectURI: server.redirectURI, hostId: "host-1", agentName: "LingoMage")
        let authURL = attempt.authorizationURL()
        let components = try #require(URLComponents(url: authURL, resolvingAgainstBaseURL: false))
        let query = Dictionary(uniqueKeysWithValues: (components.queryItems ?? []).map { ($0.name, $0.value ?? "") })
        #expect(query["client_id"] == ChatGPTAuthConfig.dynamicClient)
        #expect(query["code_challenge_method"] == "S256")
        #expect(query["code_challenge"] == attempt.challenge)
        #expect(query["redirect_uri"] == server.redirectURI)
        #expect(query["agent_name_hint"] == "LingoMage")

        let waiter = Task { try await server.awaitCallback(attempt: attempt, timeoutSeconds: 5) }
        let callbackURL = URL(string: "\(server.redirectURI)?code=abc123&state=\(attempt.state)&client_id=client-42")!
        let (_, response) = try await URLSession.shared.data(from: callbackURL)
        #expect((response as? HTTPURLResponse)?.statusCode == 200)
        #expect(try await waiter.value == .success(code: "abc123", clientId: "client-42"))
    }

    @Test func sseTextParserExtractsCompletedTextAndErrors() throws {
        let stream = """
        event: response.created
        data: {"type":"response.created"}

        event: response.output_text.delta
        data: {"type":"response.output_text.delta","delta":"Hallo "}

        event: response.output_text.delta
        data: {"type":"response.output_text.delta","delta":"Welt!"}

        event: response.completed
        data: {"type":"response.completed"}

        """
        #expect(try SseTextParser.parse(stream) == "Hallo Welt!")

        let refusal = "event: response.refusal.done\ndata: {\"type\":\"response.refusal.done\"}\n\n"
        do { _ = try SseTextParser.parse(refusal); Issue.record("expected refusal") }
        catch { #expect((error as? AIFailure)?.code == "refused") }

        let incomplete = "event: response.incomplete\ndata: {\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n"
        do { _ = try SseTextParser.parse(incomplete); Issue.record("expected incomplete") }
        catch { #expect((error as? AIFailure)?.code == "incomplete") }
    }

    @Test func chatGPTParsesModelsAndReasoningLevels() throws {
        let json = """
        {"models":[
          {"visibility":"list","slug":"gpt-5.4","display_name":"GPT-5.4","supported_reasoning_levels":[{"effort":"low"},{"effort":"high"}]},
          {"visibility":"hidden","slug":"internal-1","display_name":"Internal"}
        ]}
        """
        let models = try ChatGPTProvider.parseModels(Data(json.utf8))
        #expect(models.count == 1)
        #expect(models[0].id == "gpt-5.4")
        #expect(models[0].name == "GPT-5.4")
        #expect(models[0].reasoningLevels == ["low", "high"])
        #expect(models[0].images == true)
    }
}
