import XCTest
import UIKit
@testable import PamNativeNotifications

/// `PushRenderingRule::deliveredEndpoint()`, the counterpart of Android's PushDeliveryRobolectricTest.
final class PushDeliveryTests: XCTestCase {
    private let credentials: PamNotificationTemplate.Credentials = { ["user-a": "token-a", "user-b": "token-b"][PamNotificationCredentials.normalize($0)] }

    override func setUp() {
        super.setUp()
        PamPushDelivery.reset()
    }

    private func rule(merged: Bool = true) -> [String: Any] {
        [
            "delivered": [
                "endpoint": [
                    "method": "POST",
                    "url": "https://api.example.com/chats/{chat_id}/delivered",
                    // No credential, so the retry path does not read the host Keychain.
                    "headers": [String: String](),
                    "body": ["up_to": merged ? "{sequence}" : "{_id}"],
                ] as [String: Any],
                "key": merged ? "{user_id}:{chat_id}" : "",
                "sequence": merged ? "{message_sequence}" : "",
            ] as [String: Any],
        ]
    }

    private func authenticated() -> [String: Any] {
        var rule = rule()
        var delivered = rule["delivered"] as! [String: Any]
        var endpoint = delivered["endpoint"] as! [String: Any]
        endpoint["headers"] = ["Authorization": "Bearer {credential:user_id}"]
        delivered["endpoint"] = endpoint
        rule["delivered"] = delivered
        return rule
    }

    private func push(chat: String = "chat-1", sequence: String? = "7", user: String = "user-a") -> [String: String] {
        var values = ["chat_id": chat, "user_id": user, "_id": "push-1"]
        values["message_sequence"] = sequence
        return values
    }

    private func receipt(_ values: [String: String]) throws -> PamPushDelivery.Receipt {
        try XCTUnwrap(PamPushDelivery.receipt(rule: rule(), variables: values, credentials: credentials))
    }

    func testReceiptNeedsEveryFieldAndTheAccountOfThePush() throws {
        let valid = try XCTUnwrap(PamPushDelivery.receipt(rule: authenticated(), variables: push(), credentials: credentials))
        XCTAssertEqual(valid.sequence, 7)
        XCTAssertEqual(valid.variables["sequence"], "7")
        for refused in [push(sequence: nil), push(sequence: ""), push(sequence: "0"), push(sequence: "x"), push(chat: ""), push(chat: "."), push(chat: ".."), push(user: "user-c"), push(user: "")] {
            XCTAssertNil(PamPushDelivery.receipt(rule: authenticated(), variables: refused, credentials: credentials))
        }
        XCTAssertNil(PamPushDelivery.receipt(rule: [:], variables: push(), credentials: credentials))
        let other = try XCTUnwrap(PamPushDelivery.receipt(rule: authenticated(), variables: push(user: "user-b"), credentials: credentials))
        XCTAssertNotEqual(valid.identity, other.identity)
    }

    func testAPushValueNeverBecomesADotSegment() {
        for url in ["https://a.test/x/./y", "https://a.test/x/..", "https://a.test/%2E%2e/y", "https://a.test/.%2e?q=1", "https://a.test/x/..#f"] {
            XCTAssertTrue(PamNotificationEndpoint.hasDotSegments(url), url)
        }
        for url in ["https://a.test", "https://a.test/a.b/...", "https://a.test/v1.0/x", "https://a.test/x?p=/../y"] {
            XCTAssertFalse(PamNotificationEndpoint.hasDotSegments(url), url)
        }
        // Every endpoint is covered, replies included: no request is made.
        let refused = expectation(description: "refused")
        PamNotificationEndpoint.send(["method": "POST", "url": "https://a.test/chats/{chat_id}/read"], variables: ["chat_id": ".."]) { status in
            XCTAssertEqual(status, 0)
            refused.fulfill()
        }
        wait(for: [refused], timeout: 1)
    }

    func testAnOlderOrRepeatedSequenceIsNotSentAgain() throws {
        var sequences: [Int64] = []
        let send: PamPushDelivery.Send = { receipt, completion in
            sequences.append(receipt.sequence)
            completion(204)
        }
        var results: [Bool] = []
        for sequence in ["7", "7", "5", "9"] {
            PamPushDelivery.deliver(try receipt(push(sequence: sequence)), send: send) { results.append($0) }
        }
        XCTAssertEqual(sequences, [7, 9])
        XCTAssertEqual(results, [true, false, false, true])
    }

    func testAFinalAnswerIsNotRetriedAndATemporaryOneIsRetriedOnce() throws {
        for (status, expected) in [(401, 1), (404, 1), (422, 1), (302, 1), (503, 2), (0, 2)] {
            PamPushDelivery.reset()
            var calls = 0
            let done = expectation(description: "\(status)")
            PamPushDelivery.deliver(try receipt(push()), send: { _, completion in
                calls += 1
                completion(status)
            }) { delivered in
                XCTAssertFalse(delivered)
                done.fulfill()
            }
            wait(for: [done], timeout: PamPushDelivery.retryDelay + 3)
            XCTAssertEqual(calls, expected, "\(status)")
        }
    }

    func testTheBackgroundCompletionRunsOnceForBothHalvesAndAtTheLimit() {
        let both = expectation(description: "both halves")
        both.assertForOverFulfill = true
        let work = PamRemotePushWork(limit: 0.3) { result in
            XCTAssertEqual(result, .newData)
            both.fulfill()
        }
        work.finish(newData: true)
        work.finish(newData: false)
        wait(for: [both], timeout: 2)

        let limit = expectation(description: "limit")
        let stuck = PamRemotePushWork(limit: 0.1) { _ in limit.fulfill() }
        stuck.finish(newData: false)
        wait(for: [limit], timeout: 2)
        // Late work after the limit does not call UIKit again.
        stuck.finish(newData: true)
        let settled = expectation(description: "settled")
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { settled.fulfill() }
        wait(for: [settled], timeout: 2)
    }

    /// A push with an APNs alert is already on screen: the rule must not post it again.
    func testAnAlertPushIsNotRenderedASecondTime() throws {
        defer { PamPushRendering.clear() }
        try PamPushRendering.register(#"{"type":"message","field":"type","kind":2,"title":"{title}","body":"{text}"}"#)
        XCTAssertFalse(PamPushRendering.renderDisplayed(id: "1", title: "Alice", body: "Hi", dataJson: #"{"type":"message","title":"Alice"}"#))
    }
}
