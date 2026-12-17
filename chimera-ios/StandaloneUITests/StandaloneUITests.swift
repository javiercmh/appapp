import XCTest

final class StandaloneUITests: XCTestCase {
    func testDirectLaunchAndSettings() throws {
        let app = XCUIApplication()
        app.launch()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["app_card"].exists)
        let settings = app.buttons["standalone_settings"]
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "HostConfig", withExtension: "json"))
        let config = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        if config?["settingsEntry"] as? String == "integrated" {
            XCTAssertFalse(settings.exists)
            web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Profile'")).firstMatch.tap()
            web.buttons["Settings"].tap()
            let page = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'AI services and models'")).firstMatch
            XCTAssertTrue(page.waitForExistence(timeout: 8))
            page.tap()
            // With nothing connected, the services header opens the picker.
            let services = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'No services added'")).firstMatch
            XCTAssertTrue(services.waitForExistence(timeout: 8))
            services.tap()
            let add = web.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS[c] 'Add AI service'")).firstMatch
            XCTAssertTrue(add.waitForExistence(timeout: 8))
            // WebKit does not report the picker rows inside the dialog as buttons.
            let provider = web.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS[c] 'OpenRouter'")).firstMatch
            XCTAssertTrue(provider.waitForExistence(timeout: 8))
            provider.tap()
            XCTAssertTrue(app.navigationBars["OpenRouter"].waitForExistence(timeout: 5))
            app.buttons["Done"].tap()
            return
        }
        XCTAssertTrue(settings.waitForExistence(timeout: 5))
        settings.tap()
        XCTAssertTrue(app.navigationBars["App settings"].waitForExistence(timeout: 5))
        app.buttons["Done"].tap()
        XCTAssertTrue(web.waitForExistence(timeout: 5))
    }

    func testLingoMageLibrary() throws {
        let app = XCUIApplication()
        app.launch()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 20))
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "HostConfig", withExtension: "json"))
        let config = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        try XCTSkipUnless(config?["appId"] as? String == "com.wynh.lingomage")
        let library = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Library'")).firstMatch
        XCTAssertTrue(library.waitForExistence(timeout: 12))
        library.tap()
        XCTAssertTrue(web.buttons["Import story"].waitForExistence(timeout: 8))
    }

    /// Library → Import story → Photos through the iOS photo picker and on-device text recognition (Vision).
    /// Needs photo-import-page.jpg as the newest photo in the simulator's library, so it runs only when asked:
    /// `xcrun simctl addmedia <device> StandaloneUITests/photo-import-page.jpg`, then run with
    /// `TEST_RUNNER_PHOTO_IMPORT=1` (see docs/ios.md). English, whatever the simulator's language.
    func testLingoMagePhotoImportReadsOnDevice() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["PHOTO_IMPORT"] == "1", "Set TEST_RUNNER_PHOTO_IMPORT=1 after adding the photo.")
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "HostConfig", withExtension: "json"))
        let config = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        try XCTSkipUnless(config?["appId"] as? String == "com.wynh.lingomage")
        let app = XCUIApplication()
        app.launchArguments += ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launch()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 20))
        let library = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Library'")).firstMatch
        XCTAssertTrue(library.waitForExistence(timeout: 12))
        library.tap()
        let importStory = web.buttons["Import story"]
        XCTAssertTrue(importStory.waitForExistence(timeout: 8))
        importStory.tap()
        let photos = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Photo'")).firstMatch
        XCTAssertTrue(photos.waitForExistence(timeout: 8), "Photos is offered without an AI service")
        photos.tap()
        let photoLibrary = app.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Photo Library'")).firstMatch
        if photoLibrary.waitForExistence(timeout: 5) { photoLibrary.tap() }
        // The newest photo is the first cell of the picker.
        let image = app.images.matching(NSPredicate(format: "label CONTAINS[c] 'Photo'")).firstMatch
        if image.waitForExistence(timeout: 8) { image.tap() } else { app.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.3)).tap() }
        let confirm = app.buttons.matching(NSPredicate(format: "label == 'Add' OR label == 'Done'")).firstMatch
        if confirm.waitForExistence(timeout: 3) { confirm.tap() }
        XCTAssertTrue(web.staticTexts["Check the text"].waitForExistence(timeout: 30))
        let screenshot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        screenshot.name = "Check the text"; screenshot.lifetime = .keepAlways; add(screenshot)
        let text = web.textViews.firstMatch.value as? String ?? ""
        XCTAssertEqual(text, "Es war einmal ein kleiner Fuchs, der im Wald wohnte. Jeden Morgen ging er zum Fluss.\n\n"
            + "Eines Tages sah er dort einen alten Bären, der traurig am Ufer saß.")
    }
}
