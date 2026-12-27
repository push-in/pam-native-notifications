import PamNative
import Foundation
import UIKit
import UserNotifications

// iOS side of the notification pipeline (Android PamNotificationActions and
// PamPushRendering): a durable action queue drained by
// Notifications::onAction(), native endpoint delivery while PHP is suspended
// and declarative push rendering for data-only (content-available) pushes.
// Conversations, inline reply and mark-as-read live in
// PamConversationNotifications.swift, compiled only with the conversation
// option.

/// `{name}` placeholders resolved from push data and action context.
/// `{credential:user_id|recipient_user_id}` is the PamNotificationCredentials
/// token of the account named by the first non-empty listed push data field.
enum PamNotificationTemplate {
    private static let placeholder = try! NSRegularExpression(pattern: "\\{([A-Za-z0-9_.:|-]{1,128})\\}")
    private static let storageKey = "^[A-Za-z0-9_.-]{1,128}$"
    static let credentialPrefix = "credential:"
    typealias Credentials = (String) -> String?
    /// Credentials are only ever resolved in headers, never in a URL or body.
    static let noCredentials: Credentials = { _ in nil }

    static func variables(_ dataJson: String) -> [String: String] {
        guard let object = try? JSONSerialization.jsonObject(with: Data(dataJson.utf8)) as? [String: Any] else {
            return [:]
        }
        var result: [String: String] = [:]
        for (name, value) in object {
            if let text = value as? String {
                result[name] = text
            } else if let number = value as? NSNumber {
                result[name] = CFGetTypeID(number) == CFBooleanGetTypeID()
                    ? (number.boolValue ? "true" : "false")
                    : number.stringValue
            }
        }
        return result
    }

    static func render(
        _ template: String,
        _ variables: [String: String],
        encode: (String) -> String = { $0 },
        credentials: Credentials = noCredentials
    ) -> String {
        let source = template as NSString
        var output = ""
        var cursor = 0
        for match in placeholder.matches(in: template, range: NSRange(location: 0, length: source.length)) {
            output += source.substring(with: NSRange(location: cursor, length: match.range.location - cursor))
            output += encode(resolve(source.substring(with: match.range(at: 1)), variables, credentials))
            cursor = match.range.location + match.range.length
        }
        output += source.substring(from: cursor)
        return output
    }

    /// True when every placeholder in the template has a value.
    static func complete(_ template: String, _ variables: [String: String]) -> Bool {
        names(template).allSatisfy { name in
            variables[name] != nil || name == "uuid" || name == "now" || name == "action_id"
                || name.hasPrefix("storage:") || name.hasPrefix(credentialPrefix)
        }
    }

    /// Account id a `credential:` placeholder points at, or "" when the push names none.
    static func credentialAccount(_ name: String, _ variables: [String: String]) -> String {
        guard name.hasPrefix(credentialPrefix) else { return "" }
        for field in name.dropFirst(credentialPrefix.count).split(separator: "|") {
            let value = (variables[String(field)] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !value.isEmpty { return value }
        }
        return ""
    }

    /// True when a `credential:` placeholder in the template has no stored token.
    static func missingCredential(_ template: String, _ variables: [String: String], _ credentials: Credentials) -> Bool {
        names(template).contains { name in
            guard name.hasPrefix(credentialPrefix) else { return false }
            let account = credentialAccount(name, variables)
            return account.isEmpty || (credentials(account) ?? "").isEmpty
        }
    }

    /// Placeholder names a template uses.
    static func names(_ template: String) -> [String] {
        let source = template as NSString
        return placeholder.matches(in: template, range: NSRange(location: 0, length: source.length)).map {
            source.substring(with: $0.range(at: 1))
        }
    }

    private static func resolve(_ name: String, _ variables: [String: String], _ credentials: Credentials) -> String {
        if let value = variables[name] { return value }
        if name.hasPrefix(credentialPrefix) {
            let account = credentialAccount(name, variables)
            return account.isEmpty ? "" : (credentials(account) ?? "")
        }
        if name == "uuid" { return UUID().uuidString.lowercased() }
        if name == "now" { return String(Int64(Date().timeIntervalSince1970 * 1_000)) }
        if name == "action_id" { return PamNotificationActions.createActionId() }
        if name.hasPrefix("storage:") {
            let key = String(name.dropFirst("storage:".count))
            guard key.range(of: storageKey, options: .regularExpression) != nil else { return "" }
            return PamNativeStorage.string(forKey: key) ?? ""
        }
        return ""
    }
}

/// Reads values written by `Storage` (the StorageModule key space).
enum PamNativeStorage {
    static func string(forKey key: String) -> String? {
        UserDefaults.standard.string(forKey: "pam.storage.\(key)") ?? UserDefaults.standard.string(forKey: key)
    }
}

/// Executes the declarative HTTP request attached to a notification action.
enum PamNotificationEndpoint {
    private static let header = "^[A-Za-z0-9-]{1,64}$"

    /// True when a header needs a credential the push's account has no token for.
    static func missingCredential(
        _ endpoint: [String: Any],
        variables: [String: String],
        credentials: PamNotificationTemplate.Credentials = PamNotificationCredentials.token
    ) -> Bool {
        ((endpoint["headers"] as? [String: Any]) ?? [:]).values.contains { value in
            guard let raw = value as? String else { return false }
            return PamNotificationTemplate.missingCredential(raw, variables, credentials)
        }
    }

    static func send(_ endpoint: [String: Any], variables: [String: String], completion: @escaping (Int) -> Void) {
        sendForResult(endpoint, variables: variables) { status, _ in completion(status) }
    }

    /// True when a path segment of the rendered `url` is "." or "..": a push
    /// value there would send the request, and its token, to another route.
    static func hasDotSegments(_ url: String) -> Bool {
        let path = url.prefix { $0 != "?" && $0 != "#" }
        guard let authority = path.range(of: "://") else { return false }
        return path[authority.upperBound...].split(separator: "/", omittingEmptySubsequences: false).dropFirst().contains { segment in
            [".", ".."].contains(segment.lowercased().replacingOccurrences(of: "%2e", with: "."))
        }
    }

    /// HTTP status (0 without a response) and the error response's JSON `message`.
    static func sendForResult(_ endpoint: [String: Any], variables: [String: String], completion: @escaping (Int, String?) -> Void) {
        let resultCompletion = completion
        let completion = { (status: Int) in resultCompletion(status, nil) }
        let method = ((endpoint["method"] as? String) ?? "POST").uppercased()
        guard ["POST", "PUT", "PATCH", "DELETE"].contains(method), let template = endpoint["url"] as? String else {
            completion(0)
            return
        }
        let rendered = PamNotificationTemplate.render(template, variables, encode: {
            $0.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(CharacterSet(charactersIn: "-._~"))) ?? ""
        })
        guard !hasDotSegments(rendered), let url = URL(string: rendered), let scheme = url.scheme?.lowercased(), url.host != nil, url.user == nil else {
            completion(0)
            return
        }
        #if DEBUG
        guard scheme == "https" || scheme == "http" else { completion(0); return }
        #else
        guard scheme == "https" else { completion(0); return }
        #endif
        var request = URLRequest(url: url, timeoutInterval: 8)
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        for (name, value) in (endpoint["headers"] as? [String: Any]) ?? [:] {
            guard name.range(of: header, options: .regularExpression) != nil, let raw = value as? String else { continue }
            let headerValue = PamNotificationTemplate.render(raw, variables, credentials: PamNotificationCredentials.token)
            guard !headerValue.contains("\r"), !headerValue.contains("\n"), headerValue.utf8.count <= 8_192 else { continue }
            request.setValue(headerValue, forHTTPHeaderField: name)
        }
        if let body = endpoint["body"], body is [String: Any] || body is [Any],
           let data = try? JSONSerialization.data(withJSONObject: renderJson(body, variables)) {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = data
        }
        let session = URLSession(configuration: .ephemeral, delegate: PamNoRedirects(), delegateQueue: nil)
        session.dataTask(with: request) { body, response, _ in
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            var message: String?
            if status >= 400, let body, body.count <= 16_384,
               let object = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
               let text = (object["message"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty {
                message = text
            }
            resultCompletion(status, message)
            session.finishTasksAndInvalidate()
        }.resume()
    }

    static func renderJson(_ value: Any, _ variables: [String: String]) -> Any {
        if let object = value as? [String: Any] { return object.mapValues { renderJson($0, variables) } }
        if let array = value as? [Any] { return array.map { renderJson($0, variables) } }
        if let text = value as? String { return PamNotificationTemplate.render(text, variables) }
        return value
    }
}

private final class PamNoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}

/// Big picture of a notification() rule (PushRenderingRule::image()), loaded
/// on the push rendering queue like the Android renderer: HTTPS (HTTP only in
/// debug builds) or a file in the app's private `pam-files`, at most 2 MiB
/// (the Android bound), PNG, JPEG, GIF or HEIC. An image that does not load in
/// time is skipped and the notification is shown without it.
enum PamNotificationPicture {
    static let maxBytes = 2 * 1024 * 1024
    static let identifier = "pam-picture"

    static func attachment(_ source: String) -> UNNotificationAttachment? {
        guard let data = load(source), let type = imageType(data) else { return nil }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("pam-notification-pictures", isDirectory: true)
        let file = directory.appendingPathComponent(UUID().uuidString).appendingPathExtension(type.fileExtension)
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
            // On success UserNotifications moves the file into its own store.
            return try UNNotificationAttachment(
                identifier: identifier,
                url: file,
                options: [UNNotificationAttachmentOptionsTypeHintKey: type.uniformType]
            )
        } catch {
            try? FileManager.default.removeItem(at: file)
            return nil
        }
    }

    /// Image format from the leading bytes; the URL's extension is not trusted.
    static func imageType(_ data: Data) -> (uniformType: String, fileExtension: String)? {
        let bytes = [UInt8](data.prefix(12))
        if bytes.starts(with: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]) { return ("public.png", "png") }
        if bytes.starts(with: [0xFF, 0xD8, 0xFF]) { return ("public.jpeg", "jpg") }
        if bytes.starts(with: Array("GIF8".utf8)) { return ("com.compuserve.gif", "gif") }
        if bytes.count == 12, bytes[4..<8].elementsEqual("ftyp".utf8),
           ["heic", "heix", "mif1", "msf1"].contains(String(decoding: bytes[8..<12], as: UTF8.self)) {
            return ("public.heic", "heic")
        }
        return nil
    }

    static func allowed(_ url: URL) -> Bool {
        guard url.host != nil, url.user == nil, let scheme = url.scheme?.lowercased() else { return false }
        #if DEBUG
        return scheme == "https" || scheme == "http"
        #else
        return scheme == "https"
        #endif
    }

    /// GET of a remote image (also used for conversation avatars): nil for a
    /// URL `allowed` refuses, past `limit` bytes, on a non-2xx status, on a
    /// refused redirect or after about 4 seconds. Ephemeral session: the app's
    /// cookies and credentials are never sent to the image host.
    static func fetch(_ source: String, limit: Int = maxBytes) -> Data? {
        guard let url = URL(string: source), allowed(url) else { return nil }
        return PamBoundedDownload.fetch(url, limit: limit)
    }

    private static func load(_ source: String) -> Data? {
        if source.hasPrefix("https://") || source.hasPrefix("http://") {
            return fetch(source)
        }
        let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("pam-files")
        let path = source.hasPrefix("pam-file:///")
            ? String(source.dropFirst("pam-file:///".count)).removingPercentEncoding ?? ""
            : source
        guard let url = try? PamPrivateFilePath.resolve(root: root, path: path),
              let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= maxBytes else { return nil }
        return try? Data(contentsOf: url)
    }
}

/// One GET that gives up past `limit` bytes, on a non-2xx status, on a
/// redirect PamNotificationPicture does not allow, or after about 4 seconds.
private final class PamBoundedDownload: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let limit: Int
    private let result = PamBlockingResult<Data>()
    // Only touched on the session's serial delegate queue.
    private var buffer = Data()
    private var rejected = false

    private init(limit: Int) {
        self.limit = limit
    }

    static func fetch(_ url: URL, limit: Int) -> Data? {
        let download = PamBoundedDownload(limit: limit)
        let session = URLSession(configuration: .ephemeral, delegate: download, delegateQueue: nil)
        let task = session.dataTask(with: URLRequest(url: url, timeoutInterval: 2))
        task.resume()
        let data = download.result.wait(timeout: 4)
        if data == nil { task.cancel() }
        session.finishTasksAndInvalidate()
        return data
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status), response.expectedContentLength <= Int64(limit) else {
            rejected = true
            completionHandler(.cancel)
            return
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !rejected else { return }
        guard buffer.count + data.count <= limit else {
            rejected = true
            dataTask.cancel()
            return
        }
        buffer.append(data)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(request.url.map(PamNotificationPicture.allowed) == true ? request : nil)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        result.resolve(error == nil && !rejected && !buffer.isEmpty ? buffer : nil)
    }
}

struct PamNotificationError: LocalizedError {
    /// Conversations, inline reply and mark-as-read are compiled out (ADR 0022 option).
    static let conversationOff = "Needs \"plugins\": {\"notifications\": {\"conversation\": true}} in pam-native.json"
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

enum PamNotificationActionType {
    static let reply = 1
    static let markRead = 2
    static let button = 3
}

/// Durable action queue drained by Notifications::onAction() in PHP.
public enum PamNotificationActions {
    private static let lock = NSLock()
    private static let storeKey = "pam-native-notification-actions"
    private static let maxQueued = 64
    private static var waiter: ModuleCompletion?

    /// Positive, unique per action: milliseconds × 1000 + random.
    static func createActionId(now: Int64 = Int64(Date().timeIntervalSince1970 * 1_000)) -> String {
        String(now * 1_000 + Int64.random(in: 0..<1_000))
    }

    /// A new wait supersedes a stale one, as in `PushTokenRegistry.nextEvent`.
    static func next(_ completion: @escaping ModuleCompletion) {
        lock.lock()
        let superseded = waiter
        waiter = nil
        var queue = storedLocked()
        let event = queue.isEmpty ? nil : queue.removeFirst()
        if event == nil {
            waiter = completion
        } else {
            persistLocked(queue)
        }
        lock.unlock()
        superseded?(.failure, Data("superseded".utf8))
        if let event { completion(.success, event) }
    }

    static func close(_ message: String) {
        lock.lock()
        let pending = waiter
        waiter = nil
        lock.unlock()
        pending?(.failure, Data(message.utf8))
    }

    static func report(
        type: Int,
        key: String,
        text: String,
        dataJson: String,
        deepLink: String,
        status: Int,
        missingCredential: Bool = false,
        failureShown: Bool = false,
        action: String = ""
    ) {
        let payload = (try? WireMap.encode([
            "type": .integer(Int64(type)),
            "conversation": .text(key),
            "text": .text(text),
            "data": .text(dataJson),
            "deepLink": .text(deepLink),
            "handledNatively": .flag(status >= 0),
            "statusCode": .integer(Int64(max(status, 0))),
            "credentialMissing": .flag(missingCredential),
            "failureShown": .flag(failureShown),
            "action": .text(action),
            "timestamp": .integer(Int64(Date().timeIntervalSince1970 * 1_000)),
        ])) ?? Data()
        lock.lock()
        let pending = waiter
        if pending == nil {
            var queue = storedLocked()
            if queue.count >= maxQueued { queue.removeFirst() }
            queue.append(payload)
            persistLocked(queue)
        } else {
            waiter = nil
        }
        lock.unlock()
        pending?(.success, payload)
    }

    private static func storedLocked() -> [Data] {
        (UserDefaults.standard.array(forKey: storeKey) as? [String] ?? []).compactMap { Data(base64Encoded: $0) }
    }

    private static func persistLocked(_ queue: [Data]) {
        UserDefaults.standard.set(queue.suffix(maxQueued).map { $0.base64EncodedString() }, forKey: storeKey)
    }
}

/// Route focused by the PHP navigator; push rendering suppresses
/// notifications for the open screen while the app is active.
public enum PamActiveRoute {
    private static let lock = NSLock()
    private static var name = ""
    private static var params: [String: Any] = [:]
    private static var path = ""
    private static var observers: [NSObjectProtocol] = []
    static var foregroundOverride: Bool?
    private static var active = false

    static func update(name: String, paramsJson: String, path: String) {
        installObservers()
        lock.lock()
        self.name = String(name.prefix(256))
        params = (try? JSONSerialization.jsonObject(with: Data(paramsJson.utf8)) as? [String: Any]) ?? [:]
        self.path = String(path.prefix(8_192))
        lock.unlock()
    }

    private static func installObservers() {
        lock.lock()
        defer { lock.unlock() }
        guard observers.isEmpty else { return }
        let center = NotificationCenter.default
        observers = [
            center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: nil) { _ in
                lock.lock(); active = true; lock.unlock()
            },
            center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) { _ in
                lock.lock(); active = false; lock.unlock()
            },
        ]
        if Thread.isMainThread {
            active = UIApplication.shared.applicationState == .active
        } else {
            DispatchQueue.main.async {
                let state = UIApplication.shared.applicationState == .active
                lock.lock(); active = state; lock.unlock()
            }
        }
    }

    /// Suppression entries are `{route, params}`, `{path}` templates or
    /// `{foreground: true}`, optionally narrowed by `where` (field = value) and
    /// `blank` (every listed field missing or empty).
    static func matches(_ rules: [[String: Any]]?, _ variables: [String: String]) -> Bool {
        lock.lock()
        let foreground = foregroundOverride ?? active
        let currentName = name
        let currentParams = params
        let currentPath = path
        lock.unlock()
        guard foreground, let rules else { return false }
        for rule in rules {
            if (rule["foreground"] as? Bool) == true {
                let conditions = (rule["where"] as? [String: Any]) ?? [:]
                let blank = (rule["blank"] as? [String]) ?? []
                let whereMatched = conditions.allSatisfy { field, value in variables[field] == "\(value)" }
                let blankMatched = blank.allSatisfy { (variables[$0] ?? "").trimmingCharacters(in: .whitespaces).isEmpty }
                if whereMatched && blankMatched { return true }
                continue
            }
            if let routePath = rule["path"] as? String, !routePath.isEmpty {
                guard PamNotificationTemplate.complete(routePath, variables) else { continue }
                if !currentPath.isEmpty,
                   normalize(currentPath) == normalize(PamNotificationTemplate.render(routePath, variables)) {
                    return true
                }
                continue
            }
            guard !currentName.isEmpty, (rule["route"] as? String) == currentName else { continue }
            let expected = (rule["params"] as? [String: Any]) ?? [:]
            let matched = expected.allSatisfy { key, raw in
                let template = raw as? String ?? "\(raw)"
                guard PamNotificationTemplate.complete(template, variables), let actual = currentParams[key] else { return false }
                return "\(actual)" == PamNotificationTemplate.render(template, variables)
            }
            if matched { return true }
        }
        return false
    }

    static func normalize(_ value: String) -> String {
        let trimmed = value.split(separator: "?", maxSplits: 1).first.map(String.init) ?? ""
        let path = trimmed.split(separator: "#", maxSplits: 1).first.map(String.init) ?? ""
        return "/" + path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }
}

/// Declarative push rendering for data-only pushes delivered to the app
/// (`content-available`), even when PHP is suspended.
public enum PamPushRendering {
    static let kindConversation = 1
    static let kindNotification = 2
    static let kindDismiss = 3
    private static let storeKey = "pam-native-push-rendering"

    static func register(_ ruleJson: String) throws {
        guard let rule = try JSONSerialization.jsonObject(with: Data(ruleJson.utf8)) as? [String: Any],
              let type = rule["type"] as? String, !type.trimmingCharacters(in: .whitespaces).isEmpty, type.count <= 128,
              let kind = (rule["kind"] as? NSNumber)?.intValue, (kindConversation...kindDismiss).contains(kind) else {
            throw PamNotificationError("Push rendering rule is invalid")
        }
        #if !PAM_OPTION_CONVERSATION
        if kind != kindNotification || ["reply", "markRead", "replyFailures"].contains(where: { rule[$0] is [String: Any] }) {
            throw PamNotificationError(PamNotificationError.conversationOff)
        }
        #endif
        var all = UserDefaults.standard.dictionary(forKey: storeKey) ?? [:]
        all[key((rule["field"] as? String) ?? "type", type, rule["where"] as? [String: Any], rule["requires"] as? [String])] = ruleJson
        UserDefaults.standard.set(all, forKey: storeKey)
        if rule["category"] is [String: Any] { PamNotificationCategories.register() }
    }

    /// Every registered rule.
    static func rules() -> [[String: Any]] {
        (UserDefaults.standard.dictionary(forKey: storeKey) ?? [:]).values
            .compactMap { ($0 as? String).flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] } }
    }

    /// The rule for this push: type field plus every `where` condition; the most specific wins.
    static func select(_ rules: [[String: Any]], data: [String: Any]) -> [String: Any]? {
        rules.filter { candidate in
            let field = (candidate["field"] as? String) ?? "type"
            guard let value = data[field], "\(value)" == (candidate["type"] as? String) else { return false }
            let matches = ((candidate["where"] as? [String: Any]) ?? [:]).allSatisfy { key, expected in
                data[key].map { "\($0)" } == "\(expected)"
            }
            let present = ((candidate["requires"] as? [String]) ?? []).allSatisfy { key in
                guard let value = data[key], !(value is NSNull) else { return false }
                return !"\(value)".trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            }
            return matches && present
        }.max { specificity($0) < specificity($1) }
    }

    private static func specificity(_ rule: [String: Any]) -> Int {
        ((rule["where"] as? [String: Any])?.count ?? 0) + ((rule["requires"] as? [String])?.count ?? 0)
    }

    static func forget(field: String, type: String) {
        var all = UserDefaults.standard.dictionary(forKey: storeKey) ?? [:]
        let prefix = key(field, type, nil, nil)
        for name in all.keys where name == prefix || name.hasPrefix(prefix + "\u{0}") {
            all.removeValue(forKey: name)
        }
        UserDefaults.standard.set(all, forKey: storeKey)
    }

    static func clear() {
        UserDefaults.standard.removeObject(forKey: storeKey)
    }

    /// Returns true when a rule rendered (or intentionally dismissed/suppressed) the push.
    public static func render(id: String, title: String, body: String, dataJson: String) -> Bool {
        guard let (rule, variables) = match(id: id, title: title, body: body, dataJson: dataJson) else { return false }
        return apply(rule, variables: variables, dataJson: dataJson, id: id)
    }

    /// A push with an APNs alert is already on screen: its rule may only
    /// dismiss a conversation, never post the same message a second time.
    static func renderDisplayed(id: String, title: String, body: String, dataJson: String) -> Bool {
        guard let (rule, variables) = match(id: id, title: title, body: body, dataJson: dataJson),
              (rule["kind"] as? NSNumber)?.intValue == kindDismiss else { return false }
        return apply(rule, variables: variables, dataJson: dataJson, id: id)
    }

    /// An APNs alert iOS is about to show while the app is open: true when
    /// its notification or conversation rule suppresses it (the open route,
    /// or the app in the foreground), as `render` would for a data-only push.
    static func suppressesDisplayed(id: String, title: String, body: String, dataJson: String) -> Bool {
        guard let (rule, variables) = match(id: id, title: title, body: body, dataJson: dataJson) else { return false }
        switch (rule["kind"] as? NSNumber)?.intValue {
        case kindNotification, kindConversation:
            return PamActiveRoute.matches(rule["suppress"] as? [[String: Any]], variables)
        default:
            return false
        }
    }

    /// The rule of a push and the values its templates see.
    static func match(id: String, title: String, body: String, dataJson: String) -> (rule: [String: Any], variables: [String: String])? {
        guard let data = try? JSONSerialization.jsonObject(with: Data(dataJson.utf8)) as? [String: Any],
              let rule = select(rules(), data: data) else { return nil }
        var variables = PamNotificationTemplate.variables(dataJson)
        variables["_id"] = id
        variables["_title"] = title
        variables["_body"] = body
        return (rule, variables)
    }

    private static func apply(_ rule: [String: Any], variables: [String: String], dataJson: String, id: String) -> Bool {
        func text(_ template: Any?) -> String {
            guard let template = template as? String, !template.isEmpty else { return "" }
            return PamNotificationTemplate.render(template, variables).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let suppress = rule["suppress"] as? [[String: Any]]
        switch (rule["kind"] as? NSNumber)?.intValue {
        case kindDismiss, kindConversation:
            #if PAM_OPTION_CONVERSATION
            return applyConversation(rule, variables: variables, dataJson: dataJson, text: text)
            #else
            return false
            #endif
        case kindNotification:
            if PamActiveRoute.matches(suppress, variables) { return true }
            let title = text(rule["title"])
            guard !title.isEmpty else { return false }
            let content = UNMutableNotificationContent()
            content.title = title
            content.body = text(rule["body"])
            content.sound = .default
            var userInfo: [AnyHashable: Any] = [:]
            if let object = try? JSONSerialization.jsonObject(with: Data(dataJson.utf8)) { userInfo["pam.data"] = object }
            let deepLink = text(rule["deepLink"])
            if !deepLink.isEmpty { userInfo["pam.deepLink"] = deepLink }
            content.userInfo = userInfo
            // PushRenderingRule::image(): Android's BigPictureStyle is an image attachment here.
            // color(), largeIcon() and the channel() options have no iOS counterpart.
            let image = text((rule["style"] as? [String: Any])?["image"])
            if !image.isEmpty, image.utf8.count <= 8_192, let attachment = PamNotificationPicture.attachment(image) {
                content.attachments = [attachment]
            }
            UNUserNotificationCenter.current().add(
                UNNotificationRequest(identifier: "pam-push-\(id.isEmpty ? UUID().uuidString : id)", content: content, trigger: nil)
            )
            return true
        default:
            return false
        }
    }

    static func timestamp(_ value: String) -> Int64 {
        let now = Int64(Date().timeIntervalSince1970 * 1_000)
        guard !value.isEmpty else { return now }
        if let integer = Int64(value) { return (1...99_999_999_999).contains(integer) ? integer * 1_000 : integer }
        if let double = Double(value) { return Int64(double < 100_000_000_000 ? double * 1_000 : double) }
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = formatter.date(from: value) { return Int64(date.timeIntervalSince1970 * 1_000) }
        formatter.formatOptions = [.withInternetDateTime]
        return formatter.date(from: value).map { Int64($0.timeIntervalSince1970 * 1_000) } ?? now
    }

    private static func key(_ field: String, _ type: String, _ conditions: [String: Any]?, _ requires: [String]?) -> String {
        let base = "\(field)\u{0}\(type)"
        let wheres = (conditions ?? [:]).keys.sorted().map { "\($0)=\(conditions?[$0].map { "\($0)" } ?? "")" }
        let required = (requires ?? []).sorted().map { "$" + $0 }
        let all = wheres + required
        return all.isEmpty ? base : base + all.map { "\u{0}\($0)" }.joined()
    }
}

/// Thread-safe one-shot result used to bridge callback APIs synchronously on
/// background queues.
final class PamBlockingResult<Value>: @unchecked Sendable {
    private let semaphore = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var value: Value?

    func resolve(_ value: Value?) {
        lock.lock()
        self.value = value
        lock.unlock()
        semaphore.signal()
    }

    func wait(timeout seconds: TimeInterval) -> Value? {
        guard semaphore.wait(timeout: .now() + seconds) == .success else { return nil }
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}

/// Mutable background-task token shared by expiration and completion paths.
final class PamBackgroundTaskToken: @unchecked Sendable {
    private let lock = NSLock()
    private var identifier = UIBackgroundTaskIdentifier.invalid

    func begin(_ name: String) {
        let id = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            self?.end()
        }
        lock.lock()
        identifier = id
        lock.unlock()
    }

    func end() {
        lock.lock()
        let id = identifier
        identifier = .invalid
        lock.unlock()
        if id != .invalid { UIApplication.shared.endBackgroundTask(id) }
    }
}
