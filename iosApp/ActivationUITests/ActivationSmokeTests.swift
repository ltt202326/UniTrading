import XCTest

final class ActivationSmokeTests: XCTestCase {
    func testColdStartAndActivation() throws {
        continueAfterFailure = false
        let code = try XCTUnwrap(ProcessInfo.processInfo.environment["UNITRADING_LICENSE_KEY"],
                                 "The simulator runner needs its activation code")
        let app = XCUIApplication(bundleIdentifier: "com.unitrading.demo")
        app.launch()
        let field = app.secureTextFields.firstMatch
        let taggedField = app.descendants(matching: .any)["license-key"].firstMatch
        XCTAssertTrue(app.staticTexts["输入授权码"].waitForExistence(timeout: 60), "The release app must reach its activation screen")
        XCTAssertEqual(app.state, .runningForeground)
        print("IOS_COLD_START PASS")
        let input = field.exists ? field : taggedField
        XCTAssertTrue(input.waitForExistence(timeout: 20))
        input.tap()
        input.typeText(code)
        let submit = app.descendants(matching: .any)["验证并进入"].firstMatch
        XCTAssertTrue(submit.waitForExistence(timeout: 20))
        submit.tap()
        let login = app.staticTexts["登录交易账户"]
        XCTAssertTrue(login.waitForExistence(timeout: 120), "A successful activation must open the account login page")
        XCTAssertEqual(app.state, .runningForeground)
        XCTAssertTrue(login.exists)
        print("IOS_ACTIVATION PASS")
    }
}
