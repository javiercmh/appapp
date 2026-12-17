import Foundation
import ImageIO
import Vision

/// `window.AppTextRecognition`: on-device OCR with Apple's Vision framework (App² starter
/// `PACKAGING.md`, "On-device text recognition"). The image never leaves the device. Android App²
/// has no such channel, so subapps feature-detect it. Recognition runs off the main thread; a
/// request cannot be cancelled, and a reply for a page that has since changed is dropped.
@MainActor
public final class TextRecognitionChannel: RuntimeChannel {
    public let name = "AppTextRecognition"
    nonisolated static let maxImageBytes = 5 * 1024 * 1024
    nonisolated static let types = ["image/jpeg", "image/png", "image/webp"]

    public init() {}

    public func receive(_ message: String, session: RuntimeSession, reply: @escaping (String) -> Void) {
        // 5 MiB of image is about 6.7 MiB of base64; leave room for the envelope.
        guard let parsed = ChannelMessages.parse(message, maxBytes: 8 * 1024 * 1024) else { return }
        guard case .success(let request) = parsed else { return }
        switch request.action {
        case "availability":
            reply(ChannelMessages.value(request.id, ["available": true, "languages": Self.languages()]))
        case "recognize":
            let image: CGImage, hints: [String]
            do { (image, hints) = try Self.input(request.options) } catch let error as ChannelError {
                reply(ChannelMessages.error(request.id, error)); return
            } catch {
                reply(ChannelMessages.error(request.id, ChannelError("invalid_request", "The image could not be read."))); return
            }
            let page = session.page, id = request.id
            Task.detached(priority: .userInitiated) {
                let answer: String
                do { answer = ChannelMessages.value(id, try Self.recognize(image, languages: hints)) }
                catch { answer = ChannelMessages.error(id, ChannelError("recognition", "Text recognition failed.")) }
                await MainActor.run { if session.page == page { reply(answer) } }
            }
        default:
            reply(ChannelMessages.error(request.id, ChannelError("invalid_request", "Unsupported text recognition command.")))
        }
    }

    /// The BCP 47 languages the accurate recognizer reads on this OS version.
    nonisolated static func languages() -> [String] {
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        return (try? request.supportedRecognitionLanguages()) ?? []
    }

    /// Validates `{image: {mimeType, data}, languages?}` like AI images: known type, plain base64,
    /// at most 5 MiB decoded and leading bytes that match the declared type. Orientation is applied.
    nonisolated static func input(_ options: [String: Any]) throws -> (CGImage, [String]) {
        guard let image = options["image"] as? [String: Any], let mime = image["mimeType"] as? String, types.contains(mime),
              let text = image["data"] as? String, !text.isEmpty else {
            throw ChannelError("invalid_request", "image must be {mimeType, data} with a JPEG, PNG or WebP mimeType.")
        }
        guard text.utf8.count <= (maxImageBytes / 3 + 1) * 4 + 4 else { throw ChannelError("too_large", "The image is larger than 5 MiB.") }
        guard let data = Data(base64Encoded: text) else { throw ChannelError("invalid_request", "data must be plain base64.") }
        guard data.count <= maxImageBytes else { throw ChannelError("too_large", "The image is larger than 5 MiB.") }
        guard matches(data, mime) else { throw ChannelError("invalid_request", "The image bytes do not match its mimeType.") }
        var hints: [String] = []
        if let raw = options["languages"] {
            guard let list = raw as? [String], list.count <= 20, list.allSatisfy({ $0.count <= 35 }) else {
                throw ChannelError("invalid_request", "languages must be a list of BCP 47 tags.")
            }
            hints = list
        }
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let decoded = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                  kCGImageSourceCreateThumbnailFromImageAlways: true,
                  kCGImageSourceCreateThumbnailWithTransform: true,
                  kCGImageSourceThumbnailMaxPixelSize: 4096
              ] as CFDictionary) else {
            throw ChannelError("invalid_request", "The image could not be decoded.")
        }
        return (decoded, hints)
    }

    nonisolated static func matches(_ data: Data, _ mime: String) -> Bool {
        let bytes = [UInt8](data.prefix(12))
        switch mime {
        case "image/jpeg": return bytes.starts(with: [0xFF, 0xD8, 0xFF])
        case "image/png": return bytes.starts(with: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])
        default: return bytes.count == 12 && bytes.starts(with: Array("RIFF".utf8)) && Array(bytes[8..<12]) == Array("WEBP".utf8)
        }
    }

    /// `{width, height, lines: [{text, confidence, box: {x, y, width, height}}]}`, boxes as fractions
    /// of the image with the origin at the top left (Vision's origin is the bottom left).
    nonisolated static func recognize(_ image: CGImage, languages hints: [String]) throws -> [String: Any] {
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.usesLanguageCorrection = true
        let supported = (try? request.supportedRecognitionLanguages()) ?? []
        let wanted = hints.compactMap { hint in supported.first { $0.caseInsensitiveCompare(hint) == .orderedSame }
            ?? supported.first { $0.split(separator: "-").first?.lowercased() == hint.split(whereSeparator: { $0 == "-" || $0 == "_" }).first?.lowercased() } }
        if wanted.isEmpty { request.automaticallyDetectsLanguage = true } else { request.recognitionLanguages = wanted }
        try VNImageRequestHandler(cgImage: image, options: [:]).perform([request])
        let lines: [[String: Any]] = (request.results ?? []).compactMap { observation in
            guard let best = observation.topCandidates(1).first else { return nil }
            let text = best.string.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { return nil }
            let box = observation.boundingBox
            func round(_ value: CGFloat) -> Double { (Double(value) * 10_000).rounded() / 10_000 }
            return ["text": text, "confidence": round(CGFloat(best.confidence)),
                    "box": ["x": round(box.minX), "y": round(1 - box.maxY), "width": round(box.width), "height": round(box.height)]]
        }
        return ["width": image.width, "height": image.height, "lines": lines]
    }
}
