import XCTest
import PamNative
@testable import PamNativeNotifications

/// A reload restarts PHP while the process, and the wait of the replaced PHP
/// request, stay alive: the wait the new request arms takes its place.
final class ListenerReloadTests: XCTestCase {
    private typealias Answer = (status: ModuleResultStatus, payload: Data)

    private let actionStore = "pam-native-notification-actions"

    override func setUp() {
        super.setUp()
        reset()
    }

    override func tearDown() {
        reset()
        super.tearDown()
    }

    /// Drops waits and queued events another test left in the shared queues.
    private func reset() {
        PushTokenRegistry.shared.closeEvents()
        var drained = true
        while drained {
            drained = false
            PushTokenRegistry.shared.nextEvent { status, _ in drained = status == .success }
        }
        PushTokenRegistry.shared.closeEvents()
        PamNotificationActions.close("reset")
        UserDefaults.standard.removeObject(forKey: actionStore)
    }

    private func push(_ id: String) {
        PushTokenRegistry.shared.report(
            event: 1, id: id, title: "", body: "", dataJson: "{}", deepLink: "", rendered: false
        )
    }

    private func action(_ name: String) {
        PamNotificationActions.report(
            type: PamNotificationActionType.button, key: "", text: "", dataJson: "{}",
            deepLink: "", status: -1, action: name
        )
    }

    private func texts(_ results: [Answer], _ key: String) -> [WireValue?] {
        results.map { try? WireMap.decode($0.payload)[key] }
    }

    func testNewPushWaitSupersedesTheStaleOne() {
        var stale: [Answer] = []
        var active: [Answer] = []
        PushTokenRegistry.shared.nextEvent { stale.append(($0, $1)) }
        PushTokenRegistry.shared.nextEvent { active.append(($0, $1)) }
        XCTAssertEqual(stale.map(\.status), [.failure])
        XCTAssertEqual(stale.map(\.payload), [Data("superseded".utf8)])
        XCTAssertTrue(active.isEmpty)

        push("first")
        push("second")
        XCTAssertEqual(active.map(\.status), [.success])
        XCTAssertEqual(texts(active, "id"), [.text("first")])

        PushTokenRegistry.shared.nextEvent { active.append(($0, $1)) }
        XCTAssertEqual(texts(active, "id"), [.text("first"), .text("second")])
        XCTAssertEqual(stale.count, 1)
    }

    func testNewActionWaitSupersedesTheStaleOne() {
        var stale: [Answer] = []
        var active: [Answer] = []
        PamNotificationActions.next { stale.append(($0, $1)) }
        PamNotificationActions.next { active.append(($0, $1)) }
        XCTAssertEqual(stale.map(\.status), [.failure])
        XCTAssertEqual(stale.map(\.payload), [Data("superseded".utf8)])
        XCTAssertTrue(active.isEmpty)

        action("first")
        action("second")
        XCTAssertEqual(active.map(\.status), [.success])
        XCTAssertEqual(texts(active, "action"), [.text("first")])

        PamNotificationActions.next { active.append(($0, $1)) }
        XCTAssertEqual(texts(active, "action"), [.text("first"), .text("second")])
        XCTAssertEqual(stale.count, 1)
    }
}
