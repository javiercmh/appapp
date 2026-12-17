import CoreGraphics
import CoreText
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
@testable import AppAppRuntime

/// A white image with black lines of text, encoded as PNG base64, like a photographed page.
func pagePNG(_ lines: [String], width: Int = 1200, lineHeight: Int = 90) throws -> String {
    let height = lineHeight * (lines.count + 1)
    let context = try #require(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                         space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
    context.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1))
    context.fill(CGRect(x: 0, y: 0, width: width, height: height))
    let font = CTFontCreateWithName("Helvetica" as CFString, 48, nil)
    for (index, line) in lines.enumerated() {
        let text = NSAttributedString(string: line, attributes: [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): CGColor(red: 0, green: 0, blue: 0, alpha: 1)])
        context.textPosition = CGPoint(x: 40, y: height - lineHeight * (index + 1))
        CTLineDraw(CTLineCreateWithAttributedString(text), context)
    }
    let image = try #require(context.makeImage())
    let data = NSMutableData()
    let destination = try #require(CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil))
    CGImageDestinationAddImage(destination, image, nil)
    #expect(CGImageDestinationFinalize(destination))
    return (data as Data).base64EncodedString()
}

@Suite struct TextRecognitionTests {
    @Test func readsLinesTopToBottomWithBoxes() throws {
        let data = try pagePNG(["The quick brown fox", "jumps over the lazy dog"])
        let (image, hints) = try TextRecognitionChannel.input(["image": ["mimeType": "image/png", "data": data], "languages": ["en-US"]])
        #expect(hints == ["en-US"])
        let result = try TextRecognitionChannel.recognize(image, languages: hints)
        #expect(result["width"] as? Int == 1200)
        let lines = try #require(result["lines"] as? [[String: Any]])
        #expect(lines.map { $0["text"] as? String } == ["The quick brown fox", "jumps over the lazy dog"])
        let boxes = lines.compactMap { $0["box"] as? [String: Double] }
        #expect(boxes.count == 2)
        #expect(boxes[0]["y"]! < boxes[1]["y"]!, "the origin is the top left")
        #expect(boxes.allSatisfy { box in ["x", "y", "width", "height"].allSatisfy { (0...1).contains(box[$0]!) } })
        #expect(lines.allSatisfy { (0...1).contains($0["confidence"] as? Double ?? -1) })
    }

    @Test func readsJapaneseAndRussianWithoutHints() throws {
        for (line, expected) in [("今日はいい天気です", "今日はいい天気です"), ("Сегодня хорошая погода", "Сегодня хорошая погода")] {
            let (image, _) = try TextRecognitionChannel.input(["image": ["mimeType": "image/png", "data": try pagePNG([line])]])
            let lines = try TextRecognitionChannel.recognize(image, languages: [])["lines"] as? [[String: Any]]
            #expect(lines?.map { $0["text"] as? String } == [expected], "detected without a language hint")
        }
    }

    @Test func blankImageHasNoLines() throws {
        let (image, _) = try TextRecognitionChannel.input(["image": ["mimeType": "image/png", "data": try pagePNG([])]])
        #expect((try TextRecognitionChannel.recognize(image, languages: [])["lines"] as? [Any])?.isEmpty == true)
    }

    @Test func rejectsBadInput() throws {
        let png = try pagePNG(["x"])
        func code(_ options: [String: Any]) -> String? {
            do { _ = try TextRecognitionChannel.input(options); return nil } catch let error as ChannelError { return error.code } catch { return "other" }
        }
        #expect(code([:]) == "invalid_request")
        #expect(code(["image": ["mimeType": "image/gif", "data": png]]) == "invalid_request")
        #expect(code(["image": ["mimeType": "image/jpeg", "data": png]]) == "invalid_request", "bytes must match the type")
        #expect(code(["image": ["mimeType": "image/png", "data": "not base64!"]]) == "invalid_request")
        #expect(code(["image": ["mimeType": "image/png", "data": png], "languages": "en"]) == "invalid_request")
        let huge = Data(repeating: 0, count: 5 * 1024 * 1024 + 1).base64EncodedString()
        #expect(code(["image": ["mimeType": "image/png", "data": huge]]) == "too_large")
        #expect(code(["image": ["mimeType": "image/png", "data": png]]) == nil)
    }

    @Test func listsReadableLanguages() {
        let languages = TextRecognitionChannel.languages()
        #expect(languages.contains { $0.hasPrefix("en") })
        #expect(languages.contains { $0.hasPrefix("ja") })
    }
}
