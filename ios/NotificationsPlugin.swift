import BackgroundTasks
import Foundation
import UIKit
import UserNotifications

/// Shows and schedules notifications, and tells the page about taps. Works with no screen, except for asking.
final class NotificationsPlugin: WefterPlugin {
    /// Whether the screen this instance belongs to has been in front. A tap before that started the app.
    private var hasBeenActive = false

    // MARK: Permission

    /// Where the permission stands. iOS always shows scheduled notifications at their exact time.
    // @WefterMethod
    func checkPermissions(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            let state = PermissionState(settings.authorizationStatus).rawValue
            self.resolve(callback, data: ["state": state, "exactAlarms": true])
        }
    }

    /// Asks the user, when they can still be asked.
    // @WefterMethod
    func requestPermissions(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, error in
            if let error { return self.reject(callback, code: "NOTIFICATIONS_ERROR", message: error.localizedDescription) }
            UNUserNotificationCenter.current().getNotificationSettings { settings in
                self.resolve(callback, data: ["state": PermissionState(settings.authorizationStatus).rawValue])
            }
        }
    }

    /// Opens the app's page in the Settings app.
    // @WefterMethod
    func openSettings(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        openAppSettings()
        resolve(callback)
    }

    // MARK: Channels and buttons

    /// Android only: iOS has no channels.
    // @WefterMethod
    func createChannel(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        resolve(callback)
    }

    /// Android only: iOS has no channels.
    // @WefterMethod
    func deleteChannel(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        resolve(callback)
    }

    /// Replaces the button sets.
    // @WefterMethod
    func setActions(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        answer(callback) { store in
            try store.setActions(payload["sets"] as? [[String: Any]] ?? [])
            NotificationsCenter.shared.registerActions()
            return [:]
        }
    }

    // MARK: Showing and scheduling

    /// Reads the notification in a call and refuses what could never appear, while the developer is looking.
    private func checked(
        _ payload: [String: Any],
        _ callback: @escaping (Result<Any, Error>) -> Void,
        _ work: @escaping (NotificationsStore, [String: Any]) throws -> [String: Any]
    ) {
        let record = payload["notification"] as? [String: Any] ?? [:]
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            self.answer(callback) { store in
                guard PermissionState(settings.authorizationStatus) == .granted else {
                    throw WefterError(
                        code: "PERMISSION_DENIED",
                        message: "The user doesn't allow notifications. Call requestPermissions first.")
                }
                if let actions = record["actions"] as? String, store.actions(actions) == nil {
                    throw WefterError(
                        code: "UNKNOWN_ACTIONS", message: "There is no action set \"\(actions)\". Call setActions first.")
                }
                if let image = record["image"] as? String, NotificationsCenter.imageFile(image) == nil {
                    throw WefterError(code: "INVALID_IMAGE", message: "The app has no file \"\(image)\".")
                }
                return try work(store, record)
            }
        }
    }

    /// Shows a notification now.
    // @WefterMethod
    func show(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        checked(payload, callback) { _, record in
            try NotificationsCenter.shared.add(record, name: record["id"] as? String ?? "", now: true)
            return [:]
        }
    }

    /// Keeps a notification for later.
    // @WefterMethod
    func schedule(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        checked(payload, callback) { store, record in
            let next = try store.schedule(record)
            try NotificationsCenter.shared.refill()
            return ["nextAt": next]
        }
    }

    /// The notifications that wait for their time.
    // @WefterMethod
    func getScheduled(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        answer(callback) { store in
            ["notifications": store.scheduled().map { record in
                var info: [String: Any] = [:]
                for name in ["id", "title", "body", "data", "link", "repeat"] { info[name] = record[name] }
                info["nextAt"] = record["next"]
                info["state"] = record["isHanded"] as? Bool == true ? "set" : "waiting"
                return info
            }]
        }
    }

    /// Forgets scheduled notifications.
    // @WefterMethod
    func cancel(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        answer(callback) { store in
            try store.cancel(payload["ids"] as? [String] ?? [])
            try NotificationsCenter.shared.refill()
            return [:]
        }
    }

    /// The notifications the user can still see.
    // @WefterMethod
    func getShown(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        answer(callback) { _ in ["notifications": NotificationsCenter.shared.shown()] }
    }

    /// Removes notifications from the screen.
    // @WefterMethod
    func dismiss(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        answer(callback) { _ in
            NotificationsCenter.shared.dismiss(payload["ids"] as? [String] ?? [])
            return [:]
        }
    }

    /// Sets the number on the app icon.
    // @WefterMethod
    func setBadge(payload: [String: Any], callback: @escaping (Result<Any, Error>) -> Void) throws {
        UNUserNotificationCenter.current().setBadgeCount((payload["count"] as? NSNumber)?.intValue ?? 0) { error in
            if let error { return self.reject(callback, code: "NOTIFICATIONS_ERROR", message: error.localizedDescription) }
            self.resolve(callback)
        }
    }

    /// Works out an answer on the notifications' queue.
    private func answer(
        _ callback: @escaping (Result<Any, Error>) -> Void,
        _ work: @escaping (NotificationsStore) throws -> [String: Any]
    ) {
        NotificationsCenter.shared.async(work) { result in
            callback(result.map { $0 as Any }.mapError { error in
                error as? WefterError
                    ?? WefterError(code: "NOTIFICATIONS_ERROR", message: error.localizedDescription)
            })
        }
    }

    // MARK: Following the app

    override class func appDidFinishLaunching(options: [UIApplication.LaunchOptionsKey: Any]?) throws {
        refill(withActions: true)
    }

    override func appWillEnterForeground() {
        Self.refill()
    }

    override func appDidBecomeActive() {
        hasBeenActive = true
    }

    override class func performBackgroundTask(_ task: BGTask) throws {
        refill { task.setTaskCompleted(success: $0) }
    }

    private class func refill(withActions: Bool = false, done: @escaping (Bool) -> Void = { _ in }) {
        NotificationsCenter.shared.async({ _ in
            if withActions { NotificationsCenter.shared.registerActions() }
            try NotificationsCenter.shared.refill()
        }, done: { result in
            if case .failure(let error) = result {
                NSLog("[Wefter] Scheduled notifications could not be set: %@", String(describing: error))
            }
            done((try? result.get()) != nil)
        })
    }

    // MARK: Notifications that arrive or are used

    /// Push messages are left to the Push plugin.
    override func presentationOptions(for notification: UNNotification) -> UNNotificationPresentationOptions? {
        guard !NotificationsCenter.isPush(notification) else { return nil }
        emit("notifications:received", NotificationsCenter.event(notification, withText: true))
        let isSilent = NotificationsCenter.own(notification.request.content)["foreground"] as? String == "silent"
        return isSilent ? [] : [.banner, .list, .sound, .badge]
    }

    /// A button that doesn't open the app. iOS may have started the app in the background just for this, so the
    /// jobs that wait for it, or the event's file, are all that may see it.
    override class func didReceiveNotificationResponse(
        _ response: UNNotificationResponse,
        completion: @escaping () -> Void
    ) throws -> Bool {
        let action = response.actionIdentifier
        let opensApp = action.hasSuffix(NotificationsCenter.opensApp)
            || [UNNotificationDefaultActionIdentifier, UNNotificationDismissActionIdentifier].contains(action)
        guard !opensApp else { return false }
        let event = actionEvent(response)
        let keep = { holdEvent("notifications:action", event, persist: true) }
        guard BackgroundBridge.supports("background", "trigger") else {
            keep()
            completion()
            return true
        }
        let trigger: [String: Any] = ["event": "notificationAction", "data": event]
        BackgroundBridge.call("background", "trigger", payload: trigger) { result in
            let jobs = ((try? result.get()) as? [String: Any])?["jobs"] as? [String] ?? []
            if jobs.isEmpty { keep() }
            completion()
        }
        return true
    }

    /// A tap or button that opened the app.
    override func handleNotificationResponse(_ response: UNNotificationResponse) -> Bool {
        if response.actionIdentifier != UNNotificationDismissActionIdentifier {
            Self.deliver(response, launchedApp: !hasBeenActive)
        }
        return true
    }

    private class func actionEvent(_ response: UNNotificationResponse) -> [String: Any] {
        var event = NotificationsCenter.event(response.notification)
        event["actionId"] = response.actionIdentifier.replacingOccurrences(of: NotificationsCenter.opensApp, with: "")
        if let text = response as? UNTextInputNotificationResponse { event["input"] = text.userText }
        return event
    }

    /// Hands a tap or an `opensApp` button to the page, which may still be loading. A `link` goes to `onDeepLink`
    /// as well.
    private class func deliver(_ response: UNNotificationResponse, launchedApp: Bool) {
        let isTap = response.actionIdentifier == UNNotificationDefaultActionIdentifier
        var event = isTap ? NotificationsCenter.event(response.notification) : actionEvent(response)
        if let link = event["link"] as? String, let url = URL(string: "https://localhost\(link)") {
            if launchedApp { DeepLinkInbox.shared.launch(with: url) } else { DeepLinkInbox.shared.receive(url) }
        }
        if isTap { event["launchedApp"] = launchedApp }
        holdEvent(isTap ? "notifications:tap" : "notifications:action", event)
    }
}
