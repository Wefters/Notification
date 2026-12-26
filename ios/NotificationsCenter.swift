import BackgroundTasks
import Foundation
import UserNotifications

/// Hands notifications to iOS and reads those that come back. Works with no screen. Everything but reading
/// happens on `queue`.
final class NotificationsCenter {
    static let shared = NotificationsCenter()
    static let refillTask = "dev.wefter.notifications.refill"
    /// Holds the app's own part of a notification: in `userInfo`, for local and push notifications alike.
    static let key = "wefter"
    /// Ends the identifier of buttons that open the app, so a response says which kind it is.
    static let opensApp = "\u{1F}open"

    private let queue = DispatchQueue(label: "dev.wefter.notifications")
    private let center = UNUserNotificationCenter.current()
    private var opened: NotificationsStore?

    private var store: NotificationsStore {
        if let opened { return opened }
        let folder = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let store = NotificationsStore(file: folder.appendingPathComponent("wefter-notifications.json"))
        opened = store
        return store
    }

    /// Runs `work` on the notifications' queue.
    func async<T>(_ work: @escaping (NotificationsStore) throws -> T, done: @escaping (Result<T, Error>) -> Void) {
        queue.async { done(Result { try work(self.store) }) }
    }

    /// Waits for an answer iOS gives on a queue of its own. Not for the main thread.
    private func wait<T>(_ ask: (@escaping (T) -> Void) -> Void) -> T {
        let ready = DispatchSemaphore(value: 0)
        var answer: T?
        ask {
            answer = $0
            ready.signal()
        }
        ready.wait()
        return answer!
    }

    // MARK: Scheduling

    /// Gives iOS the notifications that have room, and shows those that are late. Runs on `queue`.
    func refill() throws {
        let (wanted, late) = try store.handOver()
        let pending = wait { center.getPendingNotificationRequests(completionHandler: $0) }
        var held: Set<String> = []
        var outdated: [String] = []
        for request in pending {
            guard let revision = Self.own(request.content)["revision"] as? String else { continue }
            if wanted[request.identifier]?["revision"] as? String == revision {
                held.insert(request.identifier)
            } else {
                outdated.append(request.identifier)
            }
        }
        if !outdated.isEmpty { center.removePendingNotificationRequests(withIdentifiers: outdated) }
        for (name, record) in wanted where !held.contains(name) { try add(record, name: name) }
        for record in late { try add(record, name: record["id"] as? String ?? "", now: true) }
        askForRefill()
    }

    /// Asks iOS to start the app once there is room for more, in case nobody opens it until then. iOS may not.
    private func askForRefill() {
        guard let room = store.roomAt() else {
            return BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refillTask)
        }
        let request = BGProcessingTaskRequest(identifier: Self.refillTask)
        request.earliestBeginDate = room
        try? BGTaskScheduler.shared.submit(request)
    }

    /// Shows a notification now, or at its time.
    func add(_ record: [String: Any], name: String, now: Bool = false) throws {
        var trigger: UNNotificationTrigger?
        if !now {
            if let components = NotificationsStore.components(record, request: name) {
                trigger = UNCalendarNotificationTrigger(dateMatching: components, repeats: true)
            } else {
                let at = Date(timeIntervalSince1970: ((record["at"] as? NSNumber)?.doubleValue ?? 0) / 1000)
                trigger = UNTimeIntervalNotificationTrigger(timeInterval: max(0.1, at.timeIntervalSinceNow), repeats: false)
            }
        }
        let request = UNNotificationRequest(identifier: name, content: content(record, isWaiting: !now), trigger: trigger)
        let error: Error? = wait { center.add(request, withCompletionHandler: $0) }
        if let error { throw error }
    }

    private func content(_ record: [String: Any], isWaiting: Bool) -> UNNotificationContent {
        let content = UNMutableNotificationContent()
        content.title = record["title"] as? String ?? ""
        content.body = record["body"] as? String ?? ""
        if record["sound"] as? Bool != false { content.sound = .default }
        if let group = record["group"] as? String { content.threadIdentifier = group }
        if let actions = record["actions"] as? String { content.categoryIdentifier = actions }
        if let badge = record["badge"] as? NSNumber { content.badge = badge }
        if let image = record["image"] as? String, let attachment = attachment(image) { content.attachments = [attachment] }
        var own: [String: Any] = ["id": record["id"] ?? "", "data": record["data"] ?? [:]]
        own["link"] = record["link"]
        own["foreground"] = record["foreground"]
        // Tells requests that wait for their time apart from others, and old versions of them from new ones.
        if isWaiting { own["revision"] = record["revision"] }
        content.userInfo = [Self.key: own]
        return content
    }

    /// The file of a notification's picture, of the web app or anywhere the app can read.
    static func imageFile(_ path: String) -> URL? {
        let url: URL?
        if path.hasPrefix("file://") {
            url = URL(string: path)
        } else {
            let name = path.split(separator: "?")[0].drop { $0 == "/" }
            url = Bundle.main.bundleURL.appendingPathComponent("www").appendingPathComponent(String(name))
        }
        return url.flatMap { FileManager.default.fileExists(atPath: $0.path) ? $0 : nil }
    }

    /// iOS moves the file it gets, so it gets a copy.
    private func attachment(_ path: String) -> UNNotificationAttachment? {
        guard let file = Self.imageFile(path) else { return nil }
        let copy = FileManager.default.temporaryDirectory
            .appendingPathComponent("\(UUID().uuidString)-\(file.lastPathComponent)")
        do {
            try FileManager.default.copyItem(at: file, to: copy)
            return try UNNotificationAttachment(identifier: "image", url: copy)
        } catch {
            NSLog("[Wefter] The notification's picture %@ can't be used: %@", path, error.localizedDescription)
            return nil
        }
    }

    // MARK: Buttons

    /// Tells iOS about the button sets. Runs on `queue`.
    func registerActions() {
        let send = WefterText.get("notifications.send")
        let categories = store.actionSets.map { set in
            UNNotificationCategory(
                identifier: set["id"] as? String ?? "",
                actions: (set["actions"] as? [[String: Any]] ?? []).map { action in
                    let opens = action["opensApp"] as? Bool == true
                    let id = (action["id"] as? String ?? "") + (opens ? Self.opensApp : "")
                    let title = action["title"] as? String ?? ""
                    let options: UNNotificationActionOptions = opens ? .foreground : []
                    guard let input = action["input"] as? [String: Any] else {
                        return UNNotificationAction(identifier: id, title: title, options: options)
                    }
                    return UNTextInputNotificationAction(
                        identifier: id, title: title, options: options,
                        textInputButtonTitle: send, textInputPlaceholder: input["placeholder"] as? String ?? "")
                },
                intentIdentifiers: [])
        }
        center.setNotificationCategories(Set(categories))
    }

    // MARK: Shown notifications

    /// The notifications the user can still see. Runs on `queue`.
    func shown() -> [[String: Any]] {
        wait { center.getDeliveredNotifications(completionHandler: $0) }.map { Self.event($0, withText: true) }
    }

    /// Removes notifications from the screen. Runs on `queue`.
    func dismiss(_ ids: [String]) {
        let shown = wait { center.getDeliveredNotifications(completionHandler: $0) }
        let names = shown.filter { ids.contains(Self.event($0)["id"] as? String ?? "") }.map(\.request.identifier)
        center.removeDeliveredNotifications(withIdentifiers: names)
    }

    // MARK: Reading

    static func own(_ content: UNNotificationContent) -> [String: Any] {
        content.userInfo[key] as? [String: Any] ?? [:]
    }

    static func isPush(_ notification: UNNotification) -> Bool {
        notification.request.trigger is UNPushNotificationTrigger
    }

    /// What the page gets about a notification.
    static func event(_ notification: UNNotification, withText: Bool = false) -> [String: Any] {
        let isPush = isPush(notification)
        var event = message(notification.request.content.userInfo)
        event["id"] = own(notification.request.content)["id"] as? String
            ?? NotificationsStore.id(ofRequest: notification.request.identifier)
        event["source"] = isPush ? "push" : "local"
        if withText {
            event["title"] = notification.request.content.title
            event["body"] = notification.request.content.body
        }
        return event
    }

    /// Reads `data` and `link` from a notification's or silent message's `userInfo`.
    ///
    /// Our own part, `wefter`, holds both. A server that doesn't use it can put `link` and values of its own next
    /// to `aps`, as Apple describes. A link that isn't a page of the app is left out.
    static func message(_ userInfo: [AnyHashable: Any]) -> [String: Any] {
        let own = userInfo[key] as? [String: Any] ?? [:]
        var data: [String: Any] = [:]
        for case (let name as String, let value) in userInfo where !["aps", "link", key].contains(name) { data[name] = value }
        for (name, value) in own["data"] as? [String: Any] ?? [:] { data[name] = value }
        var message: [String: Any] = ["data": data]
        if let link = (own["link"] ?? userInfo["link"]) as? String, isOwnPage(link) { message["link"] = link }
        return message
    }

    /// Whether `link` is a path inside the app: `//` and `/\` would lead to another site.
    static func isOwnPage(_ link: String) -> Bool {
        link.range(of: #"^/(?![/\\])[^\s\\\p{Cc}]*$"#, options: .regularExpression) != nil
    }
}
