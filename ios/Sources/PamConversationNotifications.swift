#if PAM_OPTION_CONVERSATION
import PamNative
import Foundation
import Intents
import UIKit
import UserNotifications

// Conversation notifications, inline reply, mark-as-read and failed-reply
// handling (Android PamConversationNotifications). Compiled only into apps
// that set plugins.notifications.conversation: true in pam-native.json: the
// others ship no messaging code, no Intents framework and no
// NSUserActivityTypes entry, which App Review reports as hidden messaging
// features (guideline 2.5.19).

struct PamConversationPerson: Equatable {
    var name: String
    var avatar: String = ""
    var key: String = ""

    var json: [String: Any] { ["name": name, "avatar": avatar, "key": key] }

    static func from(_ json: Any?) -> PamConversationPerson? {
        guard let object = json as? [String: Any],
              let name = (object["name"] as? String)?.trimmingCharacters(in: .whitespaces), !name.isEmpty else { return nil }
        return PamConversationPerson(
            name: String(name.prefix(256)),
            avatar: String(((object["avatar"] as? String) ?? "").prefix(8_192)),
            key: String(((object["key"] as? String) ?? "").prefix(256))
        )
    }
}

struct PamConversationMessage: Equatable {
    static let maxText = 4_096
    var id: String
    var text: String
    var timestamp: Int64
    /// nil for messages written by the device user.
    var sender: PamConversationPerson?

    var json: [String: Any] {
        var value: [String: Any] = ["id": id, "text": text, "timestamp": timestamp]
        if let sender { value["sender"] = sender.json }
        return value
    }

    static func from(_ object: [String: Any]) -> PamConversationMessage {
        let timestamp = (object["timestamp"] as? NSNumber)?.int64Value ?? 0
        return PamConversationMessage(
            id: String(((object["id"] as? String) ?? "").prefix(256)),
            text: String(((object["text"] as? String) ?? "").prefix(maxText)),
            timestamp: timestamp > 0 ? timestamp : Int64(Date().timeIntervalSince1970 * 1_000),
            sender: PamConversationPerson.from(object["sender"])
        )
    }
}

/// Same JSON contract as the Android ConversationSpec.
struct PamConversationSpec {
    static let maxHistory = 25
    static let keyPattern = "^[A-Za-z0-9_.:@#/-]{1,128}$"

    var key: String
    var title = ""
    var group = false
    var me = PamConversationPerson(name: "You")
    var messages: [PamConversationMessage] = []
    var replyLabel = ""
    var markReadLabel = ""
    var replyEndpoint: [String: Any]?
    var markReadEndpoint: [String: Any]?
    var deepLink = ""
    var dataJson = "{}"
    var importance = 3
    var silent = false
    /// ReplyFailures config: send first, keep failed replies visible.
    var replyFailures: [String: Any]?

    var json: [String: Any] {
        [
            "key": key,
            "title": title,
            "group": group,
            "self": me.json,
            "messages": messages.map(\.json),
            "replyLabel": replyLabel,
            "markReadLabel": markReadLabel,
            "replyEndpoint": replyEndpoint ?? NSNull(),
            "markReadEndpoint": markReadEndpoint ?? NSNull(),
            "deepLink": deepLink,
            "data": dataJson,
            "importance": importance,
            "silent": silent,
            "replyFailures": replyFailures ?? NSNull(),
        ]
    }

    static func from(_ object: [String: Any]) throws -> PamConversationSpec {
        guard let key = object["key"] as? String, key.range(of: keyPattern, options: .regularExpression) != nil else {
            throw PamNotificationError("Conversation key must contain 1-128 safe characters")
        }
        var spec = PamConversationSpec(key: key)
        spec.title = String(((object["title"] as? String) ?? "").prefix(512))
        spec.group = (object["group"] as? Bool) ?? false
        spec.me = PamConversationPerson.from(object["self"]) ?? PamConversationPerson(name: "You")
        spec.messages = ((object["messages"] as? [[String: Any]]) ?? [])
            .prefix(maxHistory)
            .map(PamConversationMessage.from)
            .filter { !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        spec.replyLabel = String(((object["replyLabel"] as? String) ?? "").prefix(64))
        spec.markReadLabel = String(((object["markReadLabel"] as? String) ?? "").prefix(64))
        spec.replyEndpoint = object["replyEndpoint"] as? [String: Any]
        spec.markReadEndpoint = object["markReadEndpoint"] as? [String: Any]
        spec.deepLink = String(((object["deepLink"] as? String) ?? "").prefix(8_192))
        let data = (object["data"] as? String) ?? "{}"
        spec.dataJson = data.trimmingCharacters(in: .whitespaces).isEmpty ? "{}" : String(data.prefix(262_144))
        spec.importance = min(max((object["importance"] as? NSNumber)?.intValue ?? 3, 1), 4)
        spec.silent = (object["silent"] as? Bool) ?? false
        spec.replyFailures = object["replyFailures"] as? [String: Any]
        return spec
    }

    /// Merges [incoming] into the stored history (dedup by id, oldest first).
    static func merge(previous: PamConversationSpec?, incoming: PamConversationSpec) -> PamConversationSpec {
        var order: [String] = []
        var history: [String: PamConversationMessage] = [:]
        for (index, message) in ((previous?.messages ?? []) + incoming.messages).enumerated() {
            let id = message.id.isEmpty ? "auto-\(message.timestamp)-\(index)-\(message.text.hashValue)" : message.id
            if history[id] == nil { order.append(id) }
            history[id] = message
        }
        var merged = incoming
        merged.messages = Array(
            order.compactMap { history[$0] }
                .enumerated()
                .sorted { $0.element.timestamp == $1.element.timestamp ? $0.offset < $1.offset : $0.element.timestamp < $1.element.timestamp }
                .map(\.element)
                .suffix(maxHistory)
        )
        return merged
    }
}


public enum PamConversationNotifications {
    static let replyAction = "pam.conversation.reply"
    static let markReadAction = "pam.conversation.markRead"
    static let userInfoKey = "pam.conversation"
    private static let storeKey = "pam-native-conversations"
    private static let maxConversations = 64
    private static let avatarBytes = 2 * 1024 * 1024
    private static let lock = NSLock()

    static func identifier(_ key: String) -> String { "pam-conversation-\(key)" }

    /// Merges messages into the stored history and posts the notification.
    @discardableResult
    static func show(_ incoming: PamConversationSpec, completion: ((Error?) -> Void)? = nil) -> PamConversationSpec {
        lock.lock()
        let merged = PamConversationSpec.merge(previous: loadLocked(incoming.key), incoming: incoming)
        storeLocked(merged)
        lock.unlock()
        post(merged, completion: completion)
        return merged
    }

    /// Records the user's own inline reply (iOS dismisses the notification itself).
    static func appendOwnReply(key: String, text: String) {
        lock.lock()
        defer { lock.unlock() }
        guard var spec = loadLocked(key) else { return }
        spec = PamConversationSpec.merge(previous: spec, incoming: {
            var reply = spec
            reply.messages = [PamConversationMessage(
                id: "reply-\(UUID().uuidString)",
                text: text,
                timestamp: Int64(Date().timeIntervalSince1970 * 1_000),
                sender: nil
            )]
            return reply
        }())
        storeLocked(spec)
    }

    static let failedCategoryPrefix = "pam.conversation.failed."

    /// Keeps an undelivered reply of a local conversation in the tray (reason, retry, draft field).
    static func postFailure(_ spec: PamConversationSpec, failure: PamReplyFailure, text: String, actionId: String, uuid: String) {
        let failures = spec.replyFailures ?? [:]
        let retryLabel = (failures["retryLabel"] as? String) ?? "Try again"
        let category = failure.retry ? failedCategoryPrefix + categoryIdentifier(replyLabel: retryLabel, markReadLabel: "") : ""
        let center = UNUserNotificationCenter.current()
        center.getNotificationCategories { categories in
            if !category.isEmpty, !categories.contains(where: { $0.identifier == category }) {
                var next = categories
                next.insert(UNNotificationCategory(
                    identifier: category,
                    actions: [UNNotificationAction(identifier: PamNotificationCategories.retryAction, title: retryLabel, options: [])],
                    intentIdentifiers: [],
                    options: []
                ))
                center.setNotificationCategories(next)
            }
            let content = UNMutableNotificationContent()
            content.threadIdentifier = spec.key
            content.categoryIdentifier = category
            content.title = spec.title.isEmpty ? (spec.messages.last?.sender?.name ?? "") : spec.title
            content.subtitle = (failures["sender"] as? String) ?? "Not sent"
            content.body = "\(failure.text)\n“\(text)”"
            content.sound = nil
            var data = (try? JSONSerialization.jsonObject(with: Data(spec.dataJson.utf8)) as? [String: Any]) ?? [:]
            if let draftField = failures["draftField"] as? String, !draftField.isEmpty { data[draftField] = text }
            content.userInfo = [
                userInfoKey: spec.key,
                "pam.data": data,
                "pam.deepLink": spec.deepLink,
                PamNotificationCategories.retryTextKey: text,
                PamNotificationCategories.retryActionIdKey: actionId,
                PamNotificationCategories.retryUuidKey: uuid,
            ]
            center.add(UNNotificationRequest(identifier: identifier(spec.key), content: content, trigger: nil))
        }
    }

    static func cancel(key: String) {
        lock.lock()
        var all = UserDefaults.standard.dictionary(forKey: storeKey) ?? [:]
        all.removeValue(forKey: key)
        UserDefaults.standard.set(all, forKey: storeKey)
        lock.unlock()
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [identifier(key)])
    }

    static func load(key: String) -> PamConversationSpec? {
        lock.lock()
        defer { lock.unlock() }
        return loadLocked(key)
    }

    private static func loadLocked(_ key: String) -> PamConversationSpec? {
        guard let text = UserDefaults.standard.dictionary(forKey: storeKey)?[key] as? String,
              let object = try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any] else { return nil }
        return try? PamConversationSpec.from(object)
    }

    private static func storeLocked(_ spec: PamConversationSpec) {
        var all = UserDefaults.standard.dictionary(forKey: storeKey) ?? [:]
        guard let data = try? JSONSerialization.data(withJSONObject: spec.json) else { return }
        all[spec.key] = String(decoding: data, as: UTF8.self)
        if all.count > maxConversations {
            for key in all.keys.filter({ $0 != spec.key }).prefix(all.count - maxConversations) {
                all.removeValue(forKey: key)
            }
        }
        UserDefaults.standard.set(all, forKey: storeKey)
    }

    /// Category per (reply, mark-read) label pair; registered lazily.
    static func categoryIdentifier(replyLabel: String, markReadLabel: String) -> String {
        guard !replyLabel.isEmpty || !markReadLabel.isEmpty else { return "" }
        let digest = (replyLabel + "\u{0}" + markReadLabel).utf8.reduce(UInt64(1_469_598_103_934_665_603)) {
            ($0 ^ UInt64($1)) &* 1_099_511_628_211
        }
        return "pam.conversation.\(String(digest, radix: 16))"
    }

    private static func ensureCategory(_ spec: PamConversationSpec, then: @escaping (String) -> Void) {
        let identifier = categoryIdentifier(replyLabel: spec.replyLabel, markReadLabel: spec.markReadLabel)
        guard !identifier.isEmpty else {
            then("")
            return
        }
        let center = UNUserNotificationCenter.current()
        center.getNotificationCategories { categories in
            if categories.contains(where: { $0.identifier == identifier }) {
                then(identifier)
                return
            }
            var actions: [UNNotificationAction] = []
            if !spec.replyLabel.isEmpty {
                actions.append(UNTextInputNotificationAction(
                    identifier: replyAction,
                    title: spec.replyLabel,
                    options: [],
                    textInputButtonTitle: spec.replyLabel,
                    textInputPlaceholder: ""
                ))
            }
            if !spec.markReadLabel.isEmpty {
                actions.append(UNNotificationAction(identifier: markReadAction, title: spec.markReadLabel, options: []))
            }
            var next = categories
            next.insert(UNNotificationCategory(
                identifier: identifier,
                actions: actions,
                intentIdentifiers: [INSendMessageIntentIdentifier],
                options: []
            ))
            center.setNotificationCategories(next)
            then(identifier)
        }
    }

    private static func post(_ spec: PamConversationSpec, completion: ((Error?) -> Void)?) {
        // Only incoming messages alert; own replies are bookkeeping.
        guard let last = spec.messages.last, let sender = last.sender else {
            completion?(nil)
            return
        }
        ensureCategory(spec) { category in
            DispatchQueue.global(qos: .userInitiated).async {
                let content = UNMutableNotificationContent()
                content.threadIdentifier = spec.key
                content.categoryIdentifier = category
                content.title = spec.group && !spec.title.isEmpty ? spec.title : sender.name
                if spec.group { content.subtitle = sender.name }
                content.body = last.text
                content.sound = spec.silent ? nil : .default
                content.interruptionLevel = spec.importance >= 4 ? .timeSensitive : (spec.importance <= 1 ? .passive : .active)
                content.relevanceScore = spec.importance >= 3 ? 1 : 0.5
                var userInfo: [AnyHashable: Any] = [userInfoKey: spec.key]
                if let object = try? JSONSerialization.jsonObject(with: Data(spec.dataJson.utf8)) {
                    userInfo["pam.data"] = object
                }
                if !spec.deepLink.isEmpty { userInfo["pam.deepLink"] = spec.deepLink }
                content.userInfo = userInfo
                let delivered = communication(content, spec: spec, message: last, sender: sender)
                UNUserNotificationCenter.current().add(
                    UNNotificationRequest(identifier: identifier(spec.key), content: delivered, trigger: nil)
                ) { completion?($0) }
            }
        }
    }

    /// iOS 15 communication notification (sender avatar, group name). Needs
    /// the Communication Notifications capability; without it iOS shows the
    /// plain content.
    private static func communication(
        _ content: UNMutableNotificationContent,
        spec: PamConversationSpec,
        message: PamConversationMessage,
        sender: PamConversationPerson
    ) -> UNNotificationContent {
        let senderPerson = INPerson(
            personHandle: INPersonHandle(value: sender.key.isEmpty ? sender.name : sender.key, type: .unknown),
            nameComponents: nil,
            displayName: sender.name,
            image: avatar(sender.avatar).map { INImage(imageData: $0) },
            contactIdentifier: nil,
            customIdentifier: sender.key.isEmpty ? nil : sender.key
        )
        let me = INPerson(
            personHandle: INPersonHandle(value: spec.me.key.isEmpty ? "self" : spec.me.key, type: .unknown),
            nameComponents: nil,
            displayName: spec.me.name,
            image: nil,
            contactIdentifier: nil,
            customIdentifier: nil,
            isMe: true
        )
        let intent = INSendMessageIntent(
            recipients: spec.group ? [me, senderPerson] : [me],
            outgoingMessageType: .outgoingMessageText,
            content: message.text,
            speakableGroupName: spec.group && !spec.title.isEmpty ? INSpeakableString(spokenPhrase: spec.title) : nil,
            conversationIdentifier: spec.key,
            serviceName: nil,
            sender: senderPerson,
            attachments: nil
        )
        let interaction = INInteraction(intent: intent, response: nil)
        interaction.direction = .incoming
        interaction.donate(completion: nil)
        return (try? content.updating(from: intent)) ?? content
    }

    /// Avatar bytes from memory (recent downloads), the image disk cache, the private sandbox or HTTPS.
    static func avatar(_ source: String) -> Data? {
        guard !source.isEmpty else { return nil }
        if source.hasPrefix("https://") || source.hasPrefix("http://") {
            if let remembered = PamAvatarMemo.shared.get(source) { return remembered }
            let cached = PamBlockingResult<Data>()
            PamMediaDiskCache.shared.data(source: source, stableKey: nil, maxAgeMs: 0) { cached.resolve($0) }
            if let data = cached.wait(timeout: 2), !data.isEmpty, data.count <= avatarBytes {
                PamAvatarMemo.shared.put(source, data)
                return data
            }
            guard let url = URL(string: source) else { return nil }
            let downloaded = PamBlockingResult<Data>()
            // Short bounds like the Android renderer: a slow avatar must not hold the push.
            URLSession.shared.dataTask(with: URLRequest(url: url, timeoutInterval: 2)) { data, response, _ in
                let ok = (200..<300).contains((response as? HTTPURLResponse)?.statusCode ?? 0)
                downloaded.resolve(ok && (data?.count ?? 0) <= avatarBytes ? data : nil)
            }.resume()
            let data = downloaded.wait(timeout: 3)
            if let data, !data.isEmpty { PamAvatarMemo.shared.put(source, data) }
            return data
        }
        let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("pam-files")
        var path = source
        if path.hasPrefix("pam-file:///") {
            path = String(path.dropFirst("pam-file:///".count)).removingPercentEncoding ?? ""
        }
        guard let url = try? PamPrivateFilePath.resolve(root: root, path: path),
              let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= avatarBytes else { return nil }
        return try? Data(contentsOf: url)
    }
}


extension PamNotificationActions {
    /// Optional native HTTP delivery, conversation bookkeeping, then queue.
    static func handle(
        type: Int,
        key: String,
        text: String,
        retry: (actionId: String, uuid: String)? = nil,
        completion: @escaping () -> Void
    ) {
        let spec = PamConversationNotifications.load(key: key)
        let endpoint = type == PamNotificationActionType.reply ? spec?.replyEndpoint : spec?.markReadEndpoint
        var variables = PamNotificationTemplate.variables(spec?.dataJson ?? "{}")
        variables["reply"] = text
        variables["conversation"] = key
        // {action_id} / {uuid} stay fixed for this reply and its retries.
        let actionId = retry.flatMap { $0.actionId.isEmpty ? nil : $0.actionId } ?? PamNotificationActions.createActionId()
        let uuid = retry.flatMap { $0.uuid.isEmpty ? nil : $0.uuid } ?? UUID().uuidString.lowercased()
        variables["action_id"] = actionId
        variables["uuid"] = uuid
        if type == PamNotificationActionType.reply, let spec, let failures = spec.replyFailures {
            handleReplyWithFailures(spec: spec, failures: failures, endpoint: endpoint, variables: variables,
                                    key: key, text: text, actionId: actionId, uuid: uuid, completion: completion)
            return
        }
        // An endpoint authenticated per account ({credential:user_id}) is never
        // sent when the push's account has no token here: the notification is
        // dismissed and nothing goes out with another account's session.
        let missingCredential = endpoint.map { PamNotificationEndpoint.missingCredential($0, variables: variables) } ?? false
        if type == PamNotificationActionType.reply && !missingCredential {
            PamConversationNotifications.appendOwnReply(key: key, text: text)
        } else {
            PamConversationNotifications.cancel(key: key)
        }
        let finish = { (status: Int) in
            report(
                type: type,
                key: key,
                text: text,
                dataJson: spec?.dataJson ?? "{}",
                deepLink: spec?.deepLink ?? "",
                status: status,
                missingCredential: missingCredential
            )
            completion()
        }
        guard let endpoint, !missingCredential else {
            finish(-1)
            return
        }
        PamNotificationEndpoint.send(endpoint, variables: variables, completion: finish)
    }

    /// Sends first; success records the reply, failure keeps it in the tray with the reason.
    private static func handleReplyWithFailures(
        spec: PamConversationSpec,
        failures: [String: Any],
        endpoint: [String: Any]?,
        variables: [String: String],
        key: String,
        text: String,
        actionId: String,
        uuid: String,
        completion: @escaping () -> Void
    ) {
        let missingCredential = endpoint.map { PamNotificationEndpoint.missingCredential($0, variables: variables) } ?? false
        let finish = { (status: Int, message: String?) in
            let delivered = (200...299).contains(status)
            let shown = !delivered && endpoint != nil
            if delivered || endpoint == nil {
                PamConversationNotifications.appendOwnReply(key: key, text: text)
            } else {
                let failure = PamReplyFailure.resolve(failures, status: missingCredential ? 401 : status, message: message)
                PamConversationNotifications.postFailure(spec, failure: failure, text: text, actionId: actionId, uuid: uuid)
            }
            report(type: PamNotificationActionType.reply, key: key, text: text, dataJson: spec.dataJson, deepLink: spec.deepLink,
                   status: (endpoint == nil || missingCredential) ? -1 : status, missingCredential: missingCredential, failureShown: shown)
            completion()
        }
        guard let endpoint, !missingCredential else {
            finish(endpoint == nil ? -1 : 401, nil)
            return
        }
        PamNotificationEndpoint.sendForResult(endpoint, variables: variables, completion: finish)
    }
}

extension PamPushRendering {
    /// Conversation and dismiss rules (`PushRendering::forType()->conversation()` / `->dismiss()`).
    static func applyConversation(
        _ rule: [String: Any],
        variables: [String: String],
        dataJson: String,
        text: (Any?) -> String
    ) -> Bool {
        let suppress = rule["suppress"] as? [[String: Any]]
        switch (rule["kind"] as? NSNumber)?.intValue {
        case kindDismiss:
            let key = text((rule["conversation"] as? [String: Any])?["key"])
            guard !key.isEmpty else { return false }
            PamConversationNotifications.cancel(key: key)
            return true
        case kindConversation:
            if PamActiveRoute.matches(suppress, variables) { return true }
            guard let conversation = rule["conversation"] as? [String: Any],
                  let message = rule["message"] as? [String: Any] else { return false }
            let key = text(conversation["key"])
            let messageText = text(message["text"])
            let sender = text(message["sender"])
            guard !key.isEmpty, !messageText.isEmpty, !sender.isEmpty,
                  key.range(of: PamConversationSpec.keyPattern, options: .regularExpression) != nil else { return false }
            var spec = PamConversationSpec(key: key)
            spec.title = text(conversation["title"])
            spec.group = ["1", "true", "yes"].contains(text(conversation["group"]).lowercased())
            let me = (rule["self"] as? String) ?? ""
            spec.me = PamConversationPerson(name: me.trimmingCharacters(in: .whitespaces).isEmpty ? "You" : me)
            spec.messages = [PamConversationMessage(
                id: text(message["id"]),
                text: String(messageText.prefix(PamConversationMessage.maxText)),
                timestamp: timestamp(text(message["timestamp"])),
                sender: PamConversationPerson(name: sender, avatar: text(message["avatar"]), key: text(message["senderKey"]))
            )]
            let reply = rule["reply"] as? [String: Any]
            let markRead = rule["markRead"] as? [String: Any]
            // hideWhen: the push says this recipient may not reply (e.g. can_reply = "0").
            let replyHidden = ((reply?["hideWhen"] as? [String: Any]) ?? [:]).contains { field, value in
                variables[field] == "\(value)"
            }
            spec.replyLabel = replyHidden ? "" : ((reply?["label"] as? String) ?? "")
            spec.replyFailures = rule["replyFailures"] as? [String: Any]
            spec.replyEndpoint = reply?["endpoint"] as? [String: Any]
            spec.markReadLabel = (markRead?["label"] as? String) ?? ""
            spec.markReadEndpoint = markRead?["endpoint"] as? [String: Any]
            spec.deepLink = text(rule["deepLink"])
            spec.dataJson = dataJson
            spec.importance = (rule["importance"] as? NSNumber)?.intValue ?? 3
            PamConversationNotifications.show(spec)
            return true
        default:
            return false
        }
    }
}

/// What a failed inline reply shows, resolved from a ReplyFailures config.
struct PamReplyFailure: Equatable {
    let text: String
    let retry: Bool
    let keepReply: Bool

    /// `status` <= 0: no HTTP response; a missing credential counts as 401.
    static func resolve(_ config: [String: Any], status: Int, message: String?) -> PamReplyFailure {
        let entry: [String: Any]
        if status <= 0 {
            entry = (config["offline"] as? [String: Any]) ?? [:]
        } else {
            let statuses = (config["statuses"] as? [[String: Any]]) ?? []
            entry = statuses.first { candidate in
                ((candidate["codes"] as? [Any]) ?? []).contains { ($0 as? NSNumber)?.intValue == status }
            } ?? (config["otherwise"] as? [String: Any]) ?? [:]
        }
        let serverMessage = (entry["serverMessage"] as? Bool) ?? false
        let trimmed = message?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let text = status > 0 && serverMessage && !trimmed.isEmpty && trimmed.count <= 160
            ? trimmed
            : (((entry["text"] as? String).flatMap { $0.isEmpty ? nil : $0 }) ?? "Could not send.")
        return PamReplyFailure(
            text: text,
            retry: (entry["retry"] as? Bool) ?? (status <= 0),
            keepReply: (entry["keepReply"] as? Bool) ?? (status <= 0)
        )
    }
}


/// Recently loaded avatar bytes by URL, bounded by size: a conversation
/// rebuild and the sender of every push reuse them instead of downloading again.
final class PamAvatarMemo: @unchecked Sendable {
    static let shared = PamAvatarMemo()
    private let lock = NSLock()
    private var entries: [String: Data] = [:]
    private var order: [String] = []
    private var bytes = 0
    private let limit = 2 * 1_024 * 1_024

    func get(_ source: String) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return entries[source]
    }

    func put(_ source: String, _ data: Data) {
        guard data.count <= limit / 4 else { return }
        lock.lock()
        defer { lock.unlock() }
        if let previous = entries[source] {
            bytes -= previous.count
            order.removeAll { $0 == source }
        }
        entries[source] = data
        order.append(source)
        bytes += data.count
        while bytes > limit, !order.isEmpty {
            let oldest = order.removeFirst()
            bytes -= entries.removeValue(forKey: oldest)?.count ?? 0
        }
    }
}
#endif
