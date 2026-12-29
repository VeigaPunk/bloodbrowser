import XCTest

/// Uses the app as a person would, on pages that the test's own server hands out.
final class BloodBrowserUITests: XCTestCase {
    private let app = XCUIApplication()
    private let site = "localhost:8765"

    override func setUp() {
        continueAfterFailure = false
        addTeardownBlock { @MainActor [self] in if testRun?.hasSucceeded == false { shot("FAIL-" + name.filter(\.isLetter)) } }
    }

    private func launch(fresh: Bool = true) {
        app.launchArguments = fresh ? ["-fresh"] : []
        app.launch()
    }

    private func some(_ text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@ OR value CONTAINS %@", text, text)).firstMatch
    }

    @discardableResult
    private func see(_ text: String, _ timeout: TimeInterval = 40, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let e = some(text)
        XCTAssertTrue(e.waitForExistence(timeout: timeout), "no \"\(text)\" on screen", file: file, line: line)
        return e
    }

    private func button(_ label: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let b = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", label)).firstMatch
        XCTAssertTrue(b.waitForExistence(timeout: 30), "no button \"\(label)\"", file: file, line: line)
        return b
    }

    private func shot(_ name: String) {
        Thread.sleep(forTimeInterval: 1.2)
        guard let folder = ProcessInfo.processInfo.environment["SHOTS_DIR"] else { return }
        try? XCUIScreen.main.screenshot().pngRepresentation.write(to: URL(fileURLWithPath: folder).appendingPathComponent(name + ".png"))
    }

    /// The keyboard's lesson lies over the keys the first time.
    private func type(_ text: String, into field: XCUIElement) {
        XCTAssertTrue(field.waitForExistence(timeout: 30), "no field")
        field.tap()
        let lesson = app.buttons["Continue"]
        if app.keyboards.firstMatch.waitForExistence(timeout: 5), lesson.exists, app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'sliding your finger'")).firstMatch.exists { lesson.tap() }
        field.typeText(text)
    }

    private func go(_ address: String) {
        button("Address").tap()
        let field = app.textFields["address"]
        XCTAssertTrue(field.waitForExistence(timeout: 20))
        if app.buttons["Clear"].waitForExistence(timeout: 2) { app.buttons["Clear"].tap() }
        type(address + "\n", into: field)
    }

    /// From GitHub it can take a while: the runners share one address, and GitHub makes that one wait.
    private func add(_ link: String, _ patience: TimeInterval = 90) {
        button("Extensions and scripts").tap()
        button("Add from a link").tap()
        type(link + "\n", into: app.textFields["link"])
        see("Install this?", patience)
    }

    /// Its word that a thing is ready can be gone before a slow simulator looks; what follows shows that it is.
    private func install() {
        button("Install").tap()
        XCTAssertTrue(some("Install this?").waitForNonExistence(timeout: 60), "still asking")
        Thread.sleep(forTimeInterval: 3)
    }

    func test1Browsing() {
        launch()
        see("A light browser that takes your extensions and scripts")
        shot("01-start")
        go(site)
        see("Hello from the fixture")
        shot("02-page")
        app.links["second page"].tap()
        see("The second page")
        button("Menu").tap()
        shot("03-menu")
        button("Back").tap()
        see("Hello from the fixture")
        app.buttons["Ask me"].tap()
        app.alerts.buttons["OK"].tap()
        see("You are sure")
        app.links["New window"].tap()
        see("The second page")
        button("2 tabs").tap()
        shot("04-tabs")
        button("Fixture").tap()
        see("You are sure")

        button("Menu").tap()
        button("Save or read this page").tap()
        shot("05-this-page")
        button("Read as Markdown").tap()
        let text = app.textViews["text"]
        XCTAssertTrue(text.waitForExistence(timeout: 20))
        let markdown = text.value as? String ?? ""
        XCTAssertTrue(markdown.hasPrefix("# Hello from the fixture\n\nSome **bold** words and a [second page](http://localhost:8765/second.html).\n\n- One\n- Two\n  1. Deep\n\n| Name | Size |\n| --- | --- |\n| Drop | 26 |"), markdown)
        shot("06-markdown")
        button("Close").tap()
        for (what, file) in [("Save as PDF", "Saved Fixture.pdf"), ("Screenshot of the whole page", "Saved Fixture.png")] {
            button("Menu").tap()
            button("Save or read this page").tap()
            button(what).tap()
            see(file)
        }
        shot("07-saved")

        // What isn't there says so.
        go("http://localhost:8766/")
        see("This page didn't load")
        shot("08-failed")
        XCUIDevice.shared.press(.home)
        Thread.sleep(forTimeInterval: 2)
        app.terminate()
        launch(fresh: false)
        button("2 tabs").tap()
        button("Second").tap()
        see("The second page")
    }

    func test2AnExtension() {
        launch()
        go(site)
        see("Hello from the fixture")
        add("http://localhost:8765/hello.zip")
        see("Read and change your data on localhost")
        shot("10-install")
        button("Install").tap()
        see("Hello is ready")
        go(site + "/second.html")
        if !some("Hello extension saw page 1").waitForExistence(timeout: 30) {
            shot("11-no-extension")
            button("Extensions and scripts").tap()
            button("About Hello").tap()
            shot("11-about")
            button("Close").tap()
            button("Extensions and scripts").tap()
            button("Hello").tap()
            Thread.sleep(forTimeInterval: 3)
            shot("11-popup")
            XCTFail("the extension didn't change the page")
        }
        shot("11-extension-at-work")
        button("Extensions and scripts").tap()
        shot("12-list")
        button("Hello").tap()
        see("Hello popup")
        see("On Second")
        shot("13-popup")
        app.terminate()
        launch(fresh: false)
        see("Hello extension saw page 2")
        button("Extensions and scripts").tap()
        button("About Hello").tap()
        shot("14-about")
        app.switches.firstMatch.tap()
        button("Close").tap()
        go(site)
        see("Hello from the fixture")
        XCTAssertFalse(some("Hello extension saw page").waitForExistence(timeout: 5))
    }

    func test3AScript() {
        launch()
        go(site + "/second.html")
        app.links["The gold script"].tap()
        see("Install this?")
        shot("20-script")
        install()
        go(site)
        see("Gold visit 1, 200, answered")
        shot("21-script-at-work")
        go(site + "/second.html")
        see("Gold visit 2, 200, answered")
        button("Menu").tap()
        button("Start over").tap()
        see("Gold starts over")
        button("Reload").tap()
        see("Gold visit 1, 200, answered")

        button("Extensions and scripts").tap()
        button("Add from a link").tap()
        button("Write a script").tap()
        type("document.querySelector('h1').textContent = 'Written here';", into: app.textViews["script"])
        shot("22-write")
        app.buttons.matching(NSPredicate(format: "label == 'Continue'")).allElementsBoundByIndex.last?.tap()
        see("Install this?")
        install()
        go(site)
        see("Written here")
        button("Extensions and scripts").tap()
        shot("23-list")
    }

    /// Real ones, both with a side panel. The workflow has fetched them from GitHub.
    func test4SidePanels() {
        launch()
        go(site)
        add("http://localhost:8765/searchxxt.zip")
        shot("30-search-install")
        install()
        button("Extensions and scripts").tap()
        button("Search").tap()
        XCTAssertTrue(app.webViews["panel"].waitForExistence(timeout: 30), "no panel")
        see("Ask anything")
        shot("31-search-panel")
        button("Close").tap()

        add("http://localhost:8765/rosebuttonxxt.zip")
        install()
        button("Extensions and scripts").tap()
        button("rosebutton").tap()
        XCTAssertTrue(app.webViews["panel"].waitForExistence(timeout: 30), "no panel")
        shot("32-rosebutton-panel")
        let title = app.staticTexts["Hello from the fixture"]
        title.tap()
        Thread.sleep(forTimeInterval: 3)
        shot("33-rosebutton-color")
        see("rgb(")
        XCTAssertFalse(some("Cannot determine").exists, "the color was not read")
        title.press(forDuration: 1)
        shot("34-rosebutton-selected")
        title.tap()
        Thread.sleep(forTimeInterval: 3)
        shot("35-rosebutton-font")
    }

    /// By its name on GitHub, over the real network.
    func test6FromGitHub() {
        launch()
        go(site)
        add("VeigaPunk/searchxxt", 240)
        shot("50-from-github")
        install()
        button("Extensions and scripts").tap()
        button("About Search").tap()
        see("From github.com/VeigaPunk/searchxxt")
    }

    func test5SettingsAndLight() {
        launch()
        button("Menu").tap()
        button("Settings").tap()
        shot("40-settings")
        button("Colors").tap()
        button("Light").tap()
        shot("41-light")
        button("Licenses").tap()
        see("Permission is hereby granted")
        button("Close").tap()
        go(site)
        see("Hello from the fixture")
        shot("42-light-page")
    }
}
