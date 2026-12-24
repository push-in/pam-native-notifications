import Foundation

/// Delivery receipts (`PushRenderingRule::deliveredEndpoint()`): a
/// `content-available` push that woke the app is acknowledged natively, inside
/// the background time of `didReceiveRemote`. iOS has no job to hand it to, so
/// there is one quick retry and nothing is stored: the app reports what is
/// still missing when it opens.
enum PamPushDelivery {
    struct Receipt {
        /// Account(s), endpoint and key: receipts of two accounts never merge.
        let identity: String
        let sequence: Int64
        let endpoint: [String: Any]
        let variables: [String: String]
    }

    typealias Send = (Receipt, @escaping (Int) -> Void) -> Void

    static let retryDelay: TimeInterval = 2
    private static let maxRemembered = 64
    private static let builtIn: Set<String> = ["uuid", "now", "action_id"]
    private static let lock = NSLock()
    /// Highest sequence sent (or being sent) per subject, oldest first.
    private static var sent: [(identity: String, sequence: Int64)] = []

    /// The receipt `rule` asks for this push, or nil when it wants none: no
    /// endpoint, a missing or empty data field, or an account that is not
    /// signed in on this device.
    static func receipt(
        rule: [String: Any],
        variables: [String: String],
        credentials: PamNotificationTemplate.Credentials = PamNotificationCredentials.token
    ) -> Receipt? {
        guard let spec = rule["delivered"] as? [String: Any], let endpoint = spec["endpoint"] as? [String: Any] else { return nil }
        let keyTemplate = (spec["key"] as? String) ?? ""
        let sequenceTemplate = (spec["sequence"] as? String) ?? ""
        guard filled(PamNotificationTemplate.names(keyTemplate + sequenceTemplate), variables) else { return nil }

        var known = variables
        var sequence: Int64 = 1
        if !sequenceTemplate.isEmpty {
            let rendered = PamNotificationTemplate.render(sequenceTemplate, variables).trimmingCharacters(in: .whitespaces)
            guard let value = Int64(rendered), value > 0 else { return nil }
            sequence = value
            known["sequence"] = String(value)
        }
        let names = strings(endpoint).flatMap { PamNotificationTemplate.names($0) }
        guard filled(names, known),
              !PamNotificationEndpoint.hasDotSegments(PamNotificationTemplate.render((endpoint["url"] as? String) ?? "", known)),
              !PamNotificationEndpoint.missingCredential(endpoint, variables: variables, credentials: credentials) else { return nil }

        let accounts = Set(names.map { PamNotificationCredentials.normalize(PamNotificationTemplate.credentialAccount($0, variables)) })
        let key = sequenceTemplate.isEmpty ? (variables["_id"] ?? "") : PamNotificationTemplate.render(keyTemplate, variables)
        let identity = (accounts.sorted() + [(endpoint["url"] as? String) ?? "", key]).joined(separator: "\u{0}")
        return Receipt(identity: identity, sequence: sequence, endpoint: endpoint, variables: known)
    }

    /// Sends `receipt` unless an equal or higher sequence of its subject went
    /// out already. `completion` is called exactly once, true on a 2xx.
    static func deliver(_ receipt: Receipt, send: @escaping Send = request, completion: @escaping (Bool) -> Void) {
        guard reserve(receipt) else {
            completion(false)
            return
        }
        send(receipt) { status in
            guard retryable(status) else {
                completion((200..<300).contains(status))
                return
            }
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + retryDelay) {
                // Signed out meanwhile: the endpoint must not go out without its account.
                guard !PamNotificationEndpoint.missingCredential(receipt.endpoint, variables: receipt.variables) else {
                    completion(false)
                    return
                }
                send(receipt) { status in
                    if retryable(status) { release(receipt) }
                    completion((200..<300).contains(status))
                }
            }
        }
    }

    /// No answer, timeout, rate limit and server errors; anything else is final.
    static func retryable(_ status: Int) -> Bool {
        status <= 0 || status == 408 || status == 425 || status == 429 || status >= 500
    }

    static func reset() {
        lock.lock()
        sent.removeAll()
        lock.unlock()
    }

    private static func request(_ receipt: Receipt, completion: @escaping (Int) -> Void) {
        PamNotificationEndpoint.send(receipt.endpoint, variables: receipt.variables, completion: completion)
    }

    private static func reserve(_ receipt: Receipt) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if let index = sent.firstIndex(where: { $0.identity == receipt.identity }) {
            guard sent[index].sequence < receipt.sequence else { return false }
            sent.remove(at: index)
        }
        sent.append((receipt.identity, receipt.sequence))
        if sent.count > maxRemembered { sent.removeFirst() }
        return true
    }

    /// Never answered: a redelivery of the same push may try again.
    private static func release(_ receipt: Receipt) {
        lock.lock()
        defer { lock.unlock() }
        sent.removeAll { $0.identity == receipt.identity && $0.sequence == receipt.sequence }
    }

    /// True when the push carries a value for every data field in `names`.
    private static func filled(_ names: [String], _ variables: [String: String]) -> Bool {
        names.allSatisfy { name in
            if let value = variables[name] { return !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            return builtIn.contains(name) || name.hasPrefix("storage:") || name.hasPrefix(PamNotificationTemplate.credentialPrefix)
        }
    }

    private static func strings(_ value: Any) -> [String] {
        if let object = value as? [String: Any] { return object.values.flatMap { strings($0) } }
        if let array = value as? [Any] { return array.flatMap { strings($0) } }
        return (value as? String).map { [$0] } ?? []
    }
}
