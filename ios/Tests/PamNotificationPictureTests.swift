import XCTest
@testable import PamNativeNotifications

/// URL rules shared by the notification picture and the conversation avatar
/// (push-in/pam-team#1049): a refused URL never reaches the network.
final class PamNotificationPictureTests: XCTestCase {
    func testAllowedNeedsHostWithoutCredentials() {
        XCTAssertTrue(PamNotificationPicture.allowed(URL(string: "https://example.com/a.png")!))
        XCTAssertTrue(PamNotificationPicture.allowed(URL(string: "HTTPS://example.com/a.png")!))
        XCTAssertFalse(PamNotificationPicture.allowed(URL(string: "https://user@example.com/a.png")!))
        XCTAssertFalse(PamNotificationPicture.allowed(URL(string: "https://user:secret@example.com/a.png")!))
        XCTAssertFalse(PamNotificationPicture.allowed(URL(string: "ftp://example.com/a.png")!))
        XCTAssertFalse(PamNotificationPicture.allowed(URL(string: "file:///etc/hosts")!))
        XCTAssertFalse(PamNotificationPicture.allowed(URL(string: "https:/a.png")!))
    }

    func testPlainHttpOnlyInDebugBuilds() {
        #if DEBUG
        XCTAssertTrue(PamNotificationPicture.allowed(URL(string: "http://example.com/a.png")!))
        #else
        XCTAssertFalse(PamNotificationPicture.allowed(URL(string: "http://example.com/a.png")!))
        #endif
    }

    func testFetchRefusesWithoutWaiting() {
        let started = Date()
        XCTAssertNil(PamNotificationPicture.fetch("https://user:secret@example.com/a.png"))
        XCTAssertNil(PamNotificationPicture.fetch("ftp://example.com/a.png"))
        XCTAssertNil(PamNotificationPicture.fetch("not a url"))
        // The 4-second download wait is never armed for a refused URL.
        XCTAssertLessThan(Date().timeIntervalSince(started), 1)
    }
}
