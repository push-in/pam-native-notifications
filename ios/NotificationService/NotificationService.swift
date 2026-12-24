import Foundation
import UserNotifications

/// Notification Service Extension of the `deliveryReceipts` option. iOS starts
/// it for every push with an alert and `mutable-content: 1`, also when the user
/// swiped the app away, and shows the notification when it finishes.
///
/// It returns the push's receipt to the address compiled into the app and hands
/// the notification back untouched. It has no session, keychain group or App
/// Group: the receipt is the only credential, and nothing is stored or logged.
final class NotificationService: UNNotificationServiceExtension {
    /// The extension's own Info.plist, where the build puts the address; replaced in tests.
    var info = Bundle.main.infoDictionary ?? [:]
    private let lock = NSLock()
    private var show: (() -> Void)?
    private var session: URLSession?

    override func didReceive(_ request: UNNotificationRequest, withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        let content = request.content
        guard let delivery = PamDeliveryReceipt.request(userInfo: content.userInfo, info: info) else {
            contentHandler(content)
            return
        }
        lock.lock()
        show = { contentHandler(content) }
        lock.unlock()
        // The limit counts from here, whatever URLSession does with its own timeouts.
        DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + PamDeliveryReceipt.limit) { self.finish() }
        let session = URLSession(configuration: PamDeliveryReceipt.configuration(), delegate: PamReceiptNoRedirects(), delegateQueue: nil)
        // Created before `finish` can see the session: an invalidated one refuses new tasks.
        let task = session.dataTask(with: delivery) { _, _, _ in self.finish() }
        lock.lock()
        let waiting = show != nil
        if waiting { self.session = session }
        lock.unlock()
        guard waiting else { return session.invalidateAndCancel() }
        // iOS may suspend the extension as soon as the notification is handed
        // back, so it waits for the answer, whatever it is, within the limit.
        task.resume()
        session.finishTasksAndInvalidate()
    }

    override func serviceExtensionTimeWillExpire() {
        finish()
    }

    /// Shows the notification exactly once.
    private func finish() {
        lock.lock()
        let show = self.show
        let session = self.session
        self.show = nil
        self.session = nil
        lock.unlock()
        show?()
        if show != nil { session?.invalidateAndCancel() }
    }
}

enum PamDeliveryReceipt {
    /// Key beside `aps` in the push payload; an opaque value from your server.
    static let payloadKey = "pam_delivery_receipt"
    /// `plugins.notifications.deliveryReceiptUrl` of pam-native.json.
    static let addressKey = "PamDeliveryReceiptURL"
    /// The longest a notification waits for the receipt.
    static let limit: TimeInterval = 2
    private static let maxLength = 1_024

    /// The request for this push, or nil when it asks for none. The push only
    /// supplies the body: it can never choose the address.
    static func request(userInfo: [AnyHashable: Any], info: [String: Any]) -> URLRequest? {
        guard let receipt = userInfo[payloadKey] as? String, !receipt.isEmpty, receipt.utf8.count <= maxLength,
              let address = info[addressKey] as? String, let url = URL(string: address),
              url.scheme?.lowercased() == "https", let host = url.host, !host.isEmpty, url.user == nil, url.password == nil,
              let body = try? JSONSerialization.data(withJSONObject: ["receipt": receipt]) else { return nil }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: limit)
        request.httpMethod = "POST"
        request.httpBody = body
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        return request
    }

    /// No cookies, cache or credentials on disk; replaced in tests.
    static var configuration: () -> URLSessionConfiguration = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = limit
        configuration.timeoutIntervalForResource = limit
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        return configuration
    }
}

/// A redirect would hand the receipt to another address.
final class PamReceiptNoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
