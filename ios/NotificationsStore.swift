import Foundation

/// The scheduled notifications and the button sets, in one file. The time rules are the same as in
/// `NotificationsStore.kt`; change both together. Used on the notifications' own queue only.
///
/// iOS holds at most 64 notifications of an app and doesn't say which it drops beyond that, so the store keeps
/// all of them and ``handOver()`` picks those iOS gets now. A record is `NotificationRecord` in
/// `src/notifications.ts`, with `revision`, a new value each time it is scheduled, and `isHanded`, whether iOS
/// got it.
final class NotificationsStore {
    /// Room for other plugins' notifications is left below iOS's 64.
    static let maxHanded = 60
    /// Separates a notification's id from the weekday, in the requests of a repeat. Ids can't contain it.
    private static let separator = "\u{1F}"

    private let file: URL
    private let now: () -> Date
    private let calendar: () -> Calendar
    private var records: [String: [String: Any]] = [:]
    private(set) var actionSets: [[String: Any]] = []

    init(file: URL, now: @escaping () -> Date = Date.init, calendar: @escaping () -> Calendar = { .current }) {
        self.file = file
        self.now = now
        self.calendar = calendar
        load()
    }

    // MARK: Scheduled notifications

    /// Adds or replaces a scheduled notification, and returns when it is shown first.
    func schedule(_ record: [String: Any]) throws -> Int64 {
        guard let id = record["id"] as? String else { throw CocoaError(.formatting) }
        var kept = record
        kept["revision"] = UUID().uuidString
        kept["isHanded"] = false
        records[id] = kept
        try write()
        return next(kept)
    }

    /// Removes scheduled notifications.
    func cancel(_ ids: [String]) throws {
        let before = records.count
        ids.forEach { records[$0] = nil }
        if records.count != before { try write() }
    }

    /// Every scheduled notification that hasn't been shown, soonest first, with `next`.
    func scheduled() -> [[String: Any]] {
        let time = Self.ms(now())
        return records.values.map { record in
            var copy = record
            copy["next"] = next(record)
            return copy
        }
        .filter { $0["repeat"] != nil || ($0["next"] as? Int64 ?? 0) > time }
        .sorted { ($0["next"] as? Int64 ?? 0, Self.id($0)) < ($1["next"] as? Int64 ?? 0, Self.id($1)) }
    }

    /// Decides what iOS holds from now on.
    ///
    /// Repeats come first, as iOS repeats them by itself for good; the soonest one-time notifications get the
    /// rest. `late` are those whose time passed before iOS ever got them, to be shown now. Those iOS has shown
    /// are forgotten.
    func handOver() throws -> (requests: [String: [String: Any]], late: [[String: Any]]) {
        let time = Self.ms(now())
        var late: [[String: Any]] = []
        for (id, record) in records where record["repeat"] == nil && next(record) <= time {
            if record["isHanded"] as? Bool != true { late.append(record) }
            records[id] = nil
        }
        var requests: [String: [String: Any]] = [:]
        let order = scheduled().sorted { ($0["repeat"] == nil ? 1 : 0) < ($1["repeat"] == nil ? 1 : 0) }
        for record in order {
            let id = Self.id(record)
            let names = Self.requestIds(record)
            let fits = requests.count + names.count <= Self.maxHanded
            records[id]?["isHanded"] = fits
            if fits { names.forEach { requests[$0] = records[id] } }
        }
        try write()
        return (requests, late.sorted { next($0) < next($1) })
    }

    /// Whether some notifications wait for room, and when there will be some.
    func roomAt() -> Date? {
        let list = scheduled()
        guard list.contains(where: { $0["isHanded"] as? Bool != true }) else { return nil }
        let first = list.first { $0["isHanded"] as? Bool == true && $0["repeat"] == nil }
        return first.map { Date(timeIntervalSince1970: Double($0["next"] as? Int64 ?? 0) / 1000) }
    }

    // MARK: Buttons

    func setActions(_ sets: [[String: Any]]) throws {
        actionSets = sets
        try write()
    }

    /// The buttons of a set, or `nil` for an unknown set.
    func actions(_ set: String) -> [[String: Any]]? {
        actionSets.first { $0["id"] as? String == set }?["actions"] as? [[String: Any]]
    }

    // MARK: Rules

    /// The names of the requests iOS needs for a record: one, or one per weekday for a repeat on some days.
    static func requestIds(_ record: [String: Any]) -> [String] {
        let id = id(record)
        guard let days = weekdays(record), days.count < 7 else { return [id] }
        return days.map { "\(id)\(separator)\($0)" }
    }

    /// The notification's id in a request's name.
    static func id(ofRequest name: String) -> String {
        name.components(separatedBy: separator)[0]
    }

    /// The time iOS shows a request each day or week.
    static func components(_ record: [String: Any], request name: String) -> DateComponents? {
        guard let rule = record["repeat"] as? [String: Any] else { return nil }
        var components = DateComponents()
        components.hour = rule["hour"] as? Int
        components.minute = rule["minute"] as? Int
        let parts = name.components(separatedBy: separator)
        if parts.count == 2, let day = Int(parts[1]) { components.weekday = day + 1 }
        return components
    }

    private static func id(_ record: [String: Any]) -> String { record["id"] as? String ?? "" }

    private static func weekdays(_ record: [String: Any]) -> [Int]? {
        (record["repeat"] as? [String: Any])?["weekdays"] as? [Int]
    }

    private static func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1000) }

    /// When a record is shown next: its moment, or the next time the clock shows the repeat's time on one of its
    /// weekdays.
    private func next(_ record: [String: Any]) -> Int64 {
        guard record["repeat"] != nil else { return (record["at"] as? NSNumber)?.int64Value ?? 0 }
        let time = now()
        let dates = Self.requestIds(record).compactMap { name in
            Self.components(record, request: name).flatMap {
                calendar().nextDate(after: time, matching: $0, matchingPolicy: .nextTime)
            }
        }
        return dates.min().map(Self.ms) ?? .max
    }

    // MARK: File

    private func load() {
        guard let data = try? Data(contentsOf: file) else { return }
        guard let state = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
            let list = state["scheduled"] as? [[String: Any]]
        else {
            // Kept for a look at what went wrong; starting over is better than failing on every call.
            try? FileManager.default.moveItem(at: file, to: file.appendingPathExtension("broken"))
            return
        }
        for record in list { records[Self.id(record)] = record }
        actionSets = state["actions"] as? [[String: Any]] ?? []
    }

    private func write() throws {
        let state: [String: Any] = ["version": 1, "scheduled": Array(records.values), "actions": actionSets]
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONSerialization.data(withJSONObject: state)
            .write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        var target = file
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try target.setResourceValues(values)
    }
}
