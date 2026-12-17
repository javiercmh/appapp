import XCTest

/// End-to-end checks on the simulator with the bundled Starter Demo. Controls are found by
/// accessibility identifier (native) or by the Starter Demo's own field placeholder/role (web).
final class StarterDemoUITests: XCTestCase {
    override func setUp() { continueAfterFailure = false }

    func launch(reset: Bool) -> XCUIApplication {
        let app = XCUIApplication()
        if reset { app.launchArguments = ["--ui-testing-reset"] }
        app.launch()
        return app
    }

    func openFirstApp(_ app: XCUIApplication) -> XCUIElement {
        let card = app.buttons["app_card"].firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 10))
        card.tap()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.waitForExistence(timeout: 10))
        return web
    }

    func testStarterDemoRunsAndKeepsNotesAcrossRestart() {
        var app = launch(reset: true)
        XCTAssertEqual(app.buttons.matching(identifier: "app_card").count, 1, "first launch seeds one Starter Demo")
        var web = openFirstApp(app)
        let field = web.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 15), "the Starter Demo rendered its composer")
        let note = "Note \(Int.random(in: 1000...9999)) from iPhone"
        field.tap()
        field.typeText(note)
        let save = web.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'workspace'")).firstMatch
        XCTAssertTrue(save.waitForExistence(timeout: 5))
        save.tap()
        XCTAssertTrue(web.staticTexts[note].waitForExistence(timeout: 5), "the note is shown after saving")
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = "runtime-after-save"
        shot.lifetime = .keepAlways
        add(shot)

        // Terminate the process and launch again: the note must come back from data/entries.json.
        app.terminate()
        app = launch(reset: false)
        web = openFirstApp(app)
        XCTAssertTrue(web.staticTexts[note].waitForExistence(timeout: 15), "the note survived a restart")
        app.buttons["runtime_close"].tap()
        XCTAssertTrue(app.buttons["app_card"].firstMatch.waitForExistence(timeout: 5))
    }

    func testNewAppFromTemplateAndPermissions() {
        let app = launch(reset: true)
        XCTAssertTrue(app.buttons["app_card"].firstMatch.waitForExistence(timeout: 10))
        app.buttons["new_app"].tap()
        XCTAssertTrue(app.buttons["create_starter"].firstMatch.waitForExistence(timeout: 5))
        app.buttons["create_starter"].firstMatch.tap()
        let cards = app.buttons.matching(identifier: "app_card")
        expectation(for: NSPredicate(format: "count == 2"), evaluatedWith: cards)
        waitForExpectations(timeout: 10)

        // Permissions start off and persist when changed.
        cards.element(boundBy: 1).press(forDuration: 1.0)
        XCTAssertTrue(app.buttons["permissions_app"].firstMatch.waitForExistence(timeout: 5))
        app.buttons["permissions_app"].firstMatch.tap()
        let internet = app.switches["permission_network"]
        XCTAssertTrue(internet.waitForExistence(timeout: 5))
        XCTAssertEqual(internet.value as? String, "0")
        internet.switches.firstMatch.exists ? internet.switches.firstMatch.tap() : internet.tap()
        XCTAssertEqual(internet.value as? String, "1")
    }

    func testEditSaveRunAndRestore() {
        let app = launch(reset: true)
        let card = app.buttons["app_card"].firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 10))
        card.press(forDuration: 1.0)
        XCTAssertTrue(app.buttons["edit_app"].waitForExistence(timeout: 5))
        app.buttons["edit_app"].tap()

        // Open index.html (the first core file) and change its title text.
        let files = app.buttons.matching(identifier: "editor_file")
        XCTAssertTrue(files.firstMatch.waitForExistence(timeout: 5))
        let index = files.matching(NSPredicate(format: "label BEGINSWITH 'index.html'")).firstMatch
        index.tap()
        let text = app.textViews["editor_text"]
        XCTAssertTrue(text.waitForExistence(timeout: 5))
        text.tap()
        text.typeText("<!-- edited on iPhone -->")
        app.buttons["editor_save"].tap()
        XCTAssertFalse(app.buttons["editor_save"].isEnabled, "saved: nothing left to save")
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // Run takes a snapshot, then shows the page.
        app.buttons["editor_run"].tap()
        XCTAssertTrue(app.webViews.firstMatch.textFields.firstMatch.waitForExistence(timeout: 15))
        app.buttons["runtime_close"].tap()

        // History lists the run snapshot and the initial version; restoring one closes the sheet.
        app.buttons["editor_history"].tap()
        let snapshots = app.buttons.matching(identifier: "history_snapshot")
        XCTAssertTrue(snapshots.firstMatch.waitForExistence(timeout: 5))
        XCTAssertGreaterThanOrEqual(snapshots.count, 2)
        snapshots.element(boundBy: snapshots.count - 1).tap()
        let confirm = app.buttons.matching(NSPredicate(format: "label == 'Restore'")).firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 5))
        confirm.tap()
        XCTAssertFalse(snapshots.firstMatch.waitForExistence(timeout: 2))
    }
}
