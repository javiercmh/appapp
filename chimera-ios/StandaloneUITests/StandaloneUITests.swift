import XCTest

final class StandaloneUITests: XCTestCase {
    func testDirectLaunchAndSettings() throws {
        let app = launchEnglishApp()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["app_card"].exists)
        // The page draws every settings screen; the host shows only the key field.
        XCTAssertFalse(app.buttons["standalone_settings"].exists)
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "HostConfig", withExtension: "json"))
        let config = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        try XCTSkipUnless(config?["appId"] as? String == "com.wynh.lingomage")
        dismissOnboardingIfNeeded(in: web)
        let profile = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Profile'")).firstMatch
        XCTAssertTrue(profile.waitForExistence(timeout: 12))
        profile.tap()
        let settings = web.buttons["Settings"].firstMatch
        XCTAssertTrue(settings.waitForExistence(timeout: 8))
        settings.tap()
        let page = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'AI services and models'")).firstMatch
        XCTAssertTrue(page.waitForExistence(timeout: 8))
        page.tap()
        // With nothing connected, the services header opens the picker.
        let services = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'No services added'")).firstMatch
        XCTAssertTrue(services.waitForExistence(timeout: 8))
        services.tap()
        // WebKit does not report the picker rows inside the dialog as buttons.
        let provider = web.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS[c] 'OpenRouter'")).firstMatch
        XCTAssertTrue(provider.waitForExistence(timeout: 8))
        provider.tap()
        // The first service is preceded by one notice; an earlier run may already have accepted it.
        let accept = web.buttons["Continue"]
        if accept.waitForExistence(timeout: 3) { accept.tap() }
        let key = web.secureTextFields.firstMatch
        XCTAssertTrue(key.waitForExistence(timeout: 8))
    }

    func testLingoMageImportEntryAndLibrary() throws {
        let app = launchEnglishApp()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 20))
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "HostConfig", withExtension: "json"))
        let config = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        try XCTSkipUnless(config?["appId"] as? String == "com.wynh.lingomage")
        dismissOnboardingIfNeeded(in: web)
        // Importing starts on Create, the first screen; Library is its own tab.
        XCTAssertTrue(importEntry(in: web).waitForExistence(timeout: 12))
        let library = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Library'")).firstMatch
        XCTAssertTrue(library.waitForExistence(timeout: 8))
        library.tap()
        XCTAssertTrue(web.staticTexts["Library"].firstMatch.waitForExistence(timeout: 8))
    }

    /// Create → Import a story → Photos through the iOS photo picker and on-device text recognition (Vision).
    /// Needs photo-import-page.jpg as the newest photo in the simulator's library, so it runs only when asked:
    /// `xcrun simctl addmedia <device> StandaloneUITests/photo-import-page.jpg`, then run with
    /// `TEST_RUNNER_PHOTO_IMPORT=1` (see docs/ios.md). English, whatever the simulator's language.
    func testLingoMagePhotoImportReadsOnDevice() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["PHOTO_IMPORT"] == "1", "Set TEST_RUNNER_PHOTO_IMPORT=1 after adding the photo.")
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "HostConfig", withExtension: "json"))
        let config = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        try XCTSkipUnless(config?["appId"] as? String == "com.wynh.lingomage")
        let app = launchEnglishApp()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 20))
        dismissOnboardingIfNeeded(in: web)
        let importStory = importEntry(in: web)
        XCTAssertTrue(importStory.waitForExistence(timeout: 12))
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

    private func launchEnglishApp() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments += ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launch()
        return app
    }

    private func dismissOnboardingIfNeeded(in web: XCUIElement) {
        let languageTitle = web.staticTexts["Choose the app language"].firstMatch
        let skip = web.buttons["Skip tutorial"].firstMatch
        let profile = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'Profile'")).firstMatch

        let deadline = Date().addingTimeInterval(15)
        while Date() < deadline {
            if languageTitle.exists {
                let next = web.buttons["Continue"].firstMatch
                if next.waitForExistence(timeout: 5) { next.tap() }
                if skip.waitForExistence(timeout: 8) { skip.tap() }
                _ = profile.waitForExistence(timeout: 8)
                return
            }
            if skip.exists {
                skip.tap()
                _ = profile.waitForExistence(timeout: 8)
                return
            }
            if profile.exists {
                return
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        }
    }

    private func importEntry(in web: XCUIElement) -> XCUIElement {
        web.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Import a story'")).firstMatch
    }
}
