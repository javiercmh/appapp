import AppAppCore
import AVFoundation
import Foundation

/// A failure reply `{id, error: {code, message}}`.
public struct ChannelError: Error {
    public let code: String
    public let message: String
    public init(_ code: String, _ message: String) { self.code = code; self.message = message }
}

/// A channel whose activity-owned work (pickers, playback) must stop when its screen closes.
@MainActor
public protocol ClosableChannel: AnyObject { func close() }

/// Bounded request parsing and reply formatting shared by the `{id, action, options}` channels
/// (Share, Save, Speech, Translation), like Android's `ChannelProcessor`.
public enum ChannelMessages {
    public struct Request {
        public let id: String
        public let action: String
        public let options: [String: Any]
    }

    public static func parse(_ raw: String, maxBytes: Int) -> Result<Request, ChannelError>? {
        guard raw.utf8.count <= maxBytes else {
            // The id is unknown when the message is too large to parse; answer if it is cheap to find.
            return .failure(ChannelError("too_large", "The message is too large."))
        }
        guard let object = JSON.object(raw), let id = object["id"] as? String, (1...100).contains(id.utf16.count) else { return nil }
        guard let action = object["action"] as? String else {
            return .success(Request(id: id, action: "", options: [:]))
        }
        return .success(Request(id: id, action: action, options: object["options"] as? [String: Any] ?? [:]))
    }

    public static func value(_ id: String, _ value: Any) -> String {
        JSON.string(["id": id, "value": value]) ?? error(id, ChannelError("failed", "Unserializable reply."))
    }

    public static func error(_ id: String, _ error: ChannelError) -> String {
        JSON.string(["id": id, "error": ["code": error.code, "message": error.message]])!
    }

    /// Basename restricted to ASCII letters, digits, dots, underscores and hyphens (120 max).
    public static func safeName(_ raw: String, fallback: String) -> String {
        let base = raw.split(separator: "/").last.map(String.init) ?? raw
        var mapped = String(String.UnicodeScalarView(base.unicodeScalars.map { WorkspaceFiles.isSafe($0) ? $0 : "_" }))
        while mapped.hasPrefix(".") { mapped.removeFirst() }
        if mapped.isEmpty { mapped = fallback }
        return String(mapped.prefix(120))
    }

    /// Replaces the extension with the one the MIME type requires.
    public static func forcingExtension(_ name: String, _ ext: String) -> String {
        var stem = name
        if let dot = name.lastIndex(of: "."), dot != name.startIndex { stem = String(name[..<dot]) }
        return String(stem.prefix(120 - ext.count - 1)) + "." + ext
    }
}

/// `window.AppSpeech`: text to speech with AVSpeechSynthesizer. The language always comes from the
/// subapp; new playback replaces old playback; stops on page change or close.
@MainActor
public final class SpeechChannel: NSObject, RuntimeChannel, ClosableChannel, AVSpeechSynthesizerDelegate {
    public let name = "AppSpeech"
    private let synthesizer = AVSpeechSynthesizer()
    private var current: (utterance: AVSpeechUtterance, reply: (String) -> Void, id: String)?

    public override init() {
        super.init()
        synthesizer.delegate = self
    }

    public func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        guard let parsed = ChannelMessages.parse(message, maxBytes: 512 * 1024) else { return }
        guard case .success(let request) = parsed else { return }
        do {
            switch request.action {
            case "voices":
                let voices = AVSpeechSynthesisVoice.speechVoices().map {
                    ["id": $0.identifier, "name": $0.name, "language": $0.language, "requiresNetwork": false] as [String: Any]
                }
                reply(ChannelMessages.value(request.id, ["voices": voices]))
            case "capabilities":
                reply(ChannelMessages.value(request.id, ["features": ["rate", "pitch"]]))
            case "stop":
                stopCurrent()
                reply(ChannelMessages.value(request.id, true))
            case "speak":
                let utterance = try Self.utterance(request.options)
                stopCurrent()
                current = (utterance, reply, request.id)
                synthesizer.speak(utterance)
            default:
                throw ChannelError("invalid_request", "Unsupported speech command.")
            }
        } catch let error as ChannelError {
            reply(ChannelMessages.error(request.id, error))
        } catch {
            reply(ChannelMessages.error(request.id, ChannelError("synthesis", "Speech failed.")))
        }
    }

    /// Validates the options exactly like Android: required BCP 47 language, optional matching
    /// voice, finite rate and pitch from 0.5 to 2.
    static func utterance(_ options: [String: Any]) throws -> AVSpeechUtterance {
        guard let text = options["text"] as? String, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw ChannelError("invalid_request", "Text is required.")
        }
        guard text.utf16.count <= 4000 else { throw ChannelError("invalid_request", "Text is longer than the speech engine accepts.") }
        guard let language = options["language"] as? String, Locale.Language(identifier: language).languageCode != nil,
              language.range(of: "^[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})*$", options: .regularExpression) != nil else {
            throw ChannelError("invalid_request", "A BCP 47 language such as fr-FR is required.")
        }
        func factor(_ key: String) throws -> Double {
            guard let raw = options[key] else { return 1 }
            guard let number = raw as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(), number.doubleValue.isFinite,
                  (0.5...2).contains(number.doubleValue) else {
                throw ChannelError("invalid_request", "\(key) must be a number from 0.5 to 2.")
            }
            return number.doubleValue
        }
        let rate = try factor("rate"), pitch = try factor("pitch")
        let requested = Locale.Language(identifier: language)
        let voices = AVSpeechSynthesisVoice.speechVoices()
        func sameLanguage(_ voice: AVSpeechSynthesisVoice) -> Bool {
            let candidate = Locale.Language(identifier: voice.language)
            return candidate.languageCode == requested.languageCode && (requested.script == nil || candidate.script == requested.script)
        }
        let voice: AVSpeechSynthesisVoice
        if let voiceId = options["voiceId"] {
            guard let id = voiceId as? String, let match = AVSpeechSynthesisVoice(identifier: id) else {
                throw ChannelError("voice", "The requested voice is not available.")
            }
            guard sameLanguage(match) else { throw ChannelError("voice", "The voice does not speak the requested language.") }
            voice = match
        } else if let exact = AVSpeechSynthesisVoice(language: language), sameLanguage(exact) {
            voice = exact
        } else if let regional = voices.first(where: sameLanguage) {
            voice = regional
        } else {
            throw ChannelError("missing_data", "No voice is installed for \(language). Add one in Settings → Accessibility → Spoken Content → Voices.")
        }
        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = voice
        // Android's 1.0 is normal speed; AVSpeechUtterance's default rate is 0.5.
        utterance.rate = Float(min(max(Double(AVSpeechUtteranceDefaultSpeechRate) * rate, Double(AVSpeechUtteranceMinimumSpeechRate)), Double(AVSpeechUtteranceMaximumSpeechRate)))
        utterance.pitchMultiplier = Float(pitch)
        return utterance
    }

    private func stopCurrent() {
        guard let playing = current else { return }
        current = nil
        playing.reply(ChannelMessages.value(playing.id, ["status": "cancelled"]))
        synthesizer.stopSpeaking(at: .immediate)
    }

    /// Speech never outlives its page: a reload, navigation or closed screen ends it without a reply.
    private func silence() {
        current = nil
        synthesizer.stopSpeaking(at: .immediate)
    }

    public func pageChanged(session: RuntimeSession) { silence() }
    public func close() { silence() }

    nonisolated public func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        let finished = ObjectIdentifier(utterance)
        Task { @MainActor in
            guard let playing = self.current, ObjectIdentifier(playing.utterance) == finished else { return }
            self.current = nil
            playing.reply(ChannelMessages.value(playing.id, ["status": "completed"]))
        }
    }
}
