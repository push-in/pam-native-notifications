import UserNotifications
import XCTest
@testable import PamNotificationService

/// Answers every request in memory, and records it.
private final class StubProtocol: URLProtocol {
    static var requests: [URLRequest] = []
    static var bodies: [Data] = []
    /// nil: never answers.
    static var answer: ((URLRequest) -> (Int, [String: String])?)?

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}
    override func startLoading() {
        Self.requests.append(request)
        if let stream = request.httpBodyStream {
            stream.open()
            var buffer = [UInt8](repeating: 0, count: 4_096)
            let count = stream.read(&buffer, maxLength: buffer.count)
            Self.bodies.append(Data(buffer.prefix(max(0, count))))
        }
        guard let (status, headers) = Self.answer?(request) ?? nil else { return }
        let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: headers)!
        if status == 302 {
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: URL(string: headers["Location"]!)!), redirectResponse: response)
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocolDidFinishLoading(self)
    }
}

final class NotificationServiceTests: XCTestCase {
    private let info: [String: Any] = [PamDeliveryReceipt.addressKey: "https://api.example.com/push/delivered"]
    private let push: [AnyHashable: Any] = [PamDeliveryReceipt.payloadKey: "sealed", "url": "https://evil.example/x", "text": "private text"]
    private let original = PamDeliveryReceipt.configuration

    override func setUp() {
        StubProtocol.requests = []
        StubProtocol.bodies = []
        StubProtocol.answer = { _ in (204, [:]) }
    }

    override func tearDown() { PamDeliveryReceipt.configuration = original }

    /// nil: the limit the app ships with.
    private func stub(limit: TimeInterval? = nil) {
        PamDeliveryReceipt.configuration = { [original] in
            let configuration = original()
            configuration.protocolClasses = [StubProtocol.self]
            if let limit {
                configuration.timeoutIntervalForRequest = limit
                configuration.timeoutIntervalForResource = limit
            }
            return configuration
        }
    }

    func testTheReceiptGoesToTheCompiledAddressAndCarriesNothingElse() throws {
        let request = try XCTUnwrap(PamDeliveryReceipt.request(userInfo: push, info: info))
        XCTAssertEqual(request.url?.absoluteString, "https://api.example.com/push/delivered")
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual(try JSONSerialization.jsonObject(with: XCTUnwrap(request.httpBody)) as? [String: String], ["receipt": "sealed"])
    }

    func testNoRequestWithoutAReceiptOrASafeAddress() {
        for userInfo: [AnyHashable: Any] in [[:], [PamDeliveryReceipt.payloadKey: ""], [PamDeliveryReceipt.payloadKey: 7],
                                             [PamDeliveryReceipt.payloadKey: String(repeating: "a", count: 1_025)]] {
            XCTAssertNil(PamDeliveryReceipt.request(userInfo: userInfo, info: info))
        }
        XCTAssertNil(PamDeliveryReceipt.request(userInfo: push, info: [:]))
        for address in ["", "http://api.example.com/x", "https://", "https://user:pass@api.example.com/x", "file:///x", "/x"] {
            XCTAssertNil(PamDeliveryReceipt.request(userInfo: push, info: [PamDeliveryReceipt.addressKey: address]), address)
        }
    }

    func testTheSessionKeepsNothingAndIsBounded() {
        let configuration = PamDeliveryReceipt.configuration()
        XCTAssertNil(configuration.urlCache)
        XCTAssertFalse(configuration.httpShouldSetCookies)
        XCTAssertEqual(PamDeliveryReceipt.limit, 2)
        XCTAssertEqual(configuration.timeoutIntervalForRequest, 2)
        XCTAssertEqual(configuration.timeoutIntervalForResource, 2)
    }

    func testARedirectIsNotFollowed() {
        stub()
        StubProtocol.answer = { _ in (302, ["Location": "https://evil.example/x"]) }
        let done = expectation(description: "answered")
        let session = URLSession(configuration: PamDeliveryReceipt.configuration(), delegate: PamReceiptNoRedirects(), delegateQueue: nil)
        session.dataTask(with: PamDeliveryReceipt.request(userInfo: push, info: info)!) { _, _, _ in done.fulfill() }.resume()
        wait(for: [done], timeout: 5)
        XCTAssertEqual(StubProtocol.requests.map { $0.url?.host }, ["api.example.com"])
    }

    /// Whatever happens to the receipt, the notification comes back once and untouched.
    func testTheNotificationIsAlwaysShownOnceAndUntouched() {
        // The test bundle has no address, so the service uses a stubbed one.
        for (name, answer, expire) in [
            ("delivered", { _ in (204, [:]) }, false),
            ("server error", { _ in (500, [:]) }, false),
            ("no answer", { _ in nil }, false),
            ("time over", { _ in nil }, true),
        ] as [(String, (URLRequest) -> (Int, [String: String])?, Bool)] {
            stub(limit: expire ? 30 : 1)
            StubProtocol.answer = answer
            let service = NotificationService()
            service.info = info
            let content = UNMutableNotificationContent()
            content.title = "Alice"
            content.body = "Hello"
            content.userInfo = push
            let shown = expectation(description: name)
            shown.assertForOverFulfill = true
            service.didReceive(UNNotificationRequest(identifier: name, content: content, trigger: nil)) { result in
                XCTAssertEqual(result, content, name)
                shown.fulfill()
            }
            if expire { service.serviceExtensionTimeWillExpire() }
            wait(for: [shown], timeout: 25)
            service.serviceExtensionTimeWillExpire()
        }
        XCTAssertEqual(StubProtocol.bodies.first, Data(#"{"receipt":"sealed"}"#.utf8))
    }

    /// Also when URLSession itself would wait longer.
    func testAServerThatNeverAnswersDelaysTheNotificationForTwoSeconds() {
        stub(limit: 30)
        StubProtocol.answer = { _ in nil }
        let service = NotificationService()
        service.info = info
        let content = UNMutableNotificationContent()
        content.userInfo = push
        let shown = expectation(description: "shown")
        shown.assertForOverFulfill = true
        let start = Date()
        var waited: TimeInterval = 0
        service.didReceive(UNNotificationRequest(identifier: "slow", content: content, trigger: nil)) { _ in
            waited = Date().timeIntervalSince(start)
            shown.fulfill()
        }
        // Room for a Mac that dozes off meanwhile, still short of the session's 30 seconds.
        wait(for: [shown], timeout: 25)
        XCTAssertGreaterThan(waited, 1.5)
    }

    func testAPushWithoutAReceiptIsShownAtOnce() {
        stub()
        let service = NotificationService()
        service.info = info
        let content = UNMutableNotificationContent()
        content.body = "Hello"
        var shown = 0
        service.didReceive(UNNotificationRequest(identifier: "x", content: content, trigger: nil)) { _ in shown += 1 }
        XCTAssertEqual(shown, 1)
        XCTAssertTrue(StubProtocol.requests.isEmpty)
    }
}
