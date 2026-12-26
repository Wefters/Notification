// Checks the rules of the store on a Mac, the same ones as NotificationsStoreTest.kt and iOS's limit:
//   mkdir -p /tmp/store && cp test/native/NotificationsStoreTest.swift /tmp/store/main.swift
//   swiftc -o /tmp/store/test ios/NotificationsStore.swift /tmp/store/main.swift && /tmp/store/test

import Foundation

var failed = 0
func eq<T: Equatable>(_ a: T, _ b: T, _ what: String, line: Int = #line) {
    if a != b { failed += 1; print("FAIL \(what) line \(line): \(a) != \(b)") } else { print("ok   \(what)") }
}
let file = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("wns-\(UUID().uuidString)/store.json")
var zone = TimeZone(identifier: "Europe/London")!
func at(_ text: String, _ zone: TimeZone = zone) -> Date {
    let format = DateFormatter()
    format.locale = Locale(identifier: "en_US_POSIX"); format.dateFormat = "yyyy-MM-dd'T'HH:mm:ss"; format.timeZone = zone
    return format.date(from: text)!
}
func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1000) }
var time = at("2027-01-04T08:00:00") // a Monday
func open() -> NotificationsStore {
    NotificationsStore(file: file, now: { time }, calendar: {
        var calendar = Calendar(identifier: .gregorian); calendar.timeZone = zone; return calendar
    })
}
func once(_ id: String, _ date: Date) -> [String: Any] { ["id": id, "title": id, "at": ms(date)] }
func repeats(_ id: String, _ hour: Int, _ minute: Int, _ days: [Int]) -> [String: Any] {
    ["id": id, "title": id, "repeat": ["hour": hour, "minute": minute, "weekdays": days]]
}
func ids(_ records: [[String: Any]]) -> [String] { records.map { $0["id"] as! String } }
func reset() { try? FileManager.default.removeItem(at: file) }
let everyDay = [0, 1, 2, 3, 4, 5, 6]

var s = open()
eq(try! s.schedule(once("a", time + 60)), ms(time + 60), "one-time")
_ = try! s.schedule(once("a", time + 90)); _ = try! s.schedule(once("b", time + 30))
eq(ids(s.scheduled()), ["b", "a"], "the same id replaces, soonest first")
eq(Set(try! s.handOver().requests.keys), ["a", "b"], "both are handed over")
s = open(); eq(ids(s.scheduled()), ["b", "a"], "kept after a restart")
time += 60; eq(ids(s.scheduled()), ["a"], "one iOS has shown is not listed")
let shown = try! s.handOver(); eq(shown.late.isEmpty, true, "and not shown again"); eq(Array(shown.requests.keys), ["a"], "a is left")
try! s.cancel(["a", "unknown"]); eq(try! s.handOver().requests.isEmpty, true, "cancel")

_ = try! s.schedule(once("late", time + 10)); time += 86_400
eq(ids(try! s.handOver().late), ["late"], "one iOS never got is shown late"); eq(try! s.handOver().late.isEmpty, true, "once")

// Repeats
reset(); s = open(); time = at("2027-01-04T08:00:00")
eq(try! s.schedule(repeats("w", 10, 0, [1, 3, 5])), ms(at("2027-01-04T10:00:00")), "today")
time = at("2027-01-04T10:00:03"); eq(s.scheduled()[0]["next"] as! Int64, ms(at("2027-01-06T10:00:00")), "the next weekday")
time = at("2027-01-04T10:00:00"); eq(try! s.schedule(repeats("m", 10, 0, [1])), ms(at("2027-01-11T10:00:00")), "a week later")
eq(try! s.schedule(repeats("s", 7, 30, [0])), ms(at("2027-01-10T07:30:00")), "Sunday is 0")
_ = try! s.schedule(repeats("d", 9, 15, everyDay))
let names = Set(try! s.handOver().requests.keys)
eq(names, ["w\u{1F}1", "w\u{1F}3", "w\u{1F}5", "m\u{1F}1", "s\u{1F}0", "d"], "a request per weekday, one for every day")
let part = NotificationsStore.components(repeats("s", 7, 30, [0]), request: "s\u{1F}0")!
eq([part.hour, part.minute, part.weekday], [7, 30, 1], "components of a weekday")
eq(NotificationsStore.components(repeats("d", 9, 15, everyDay), request: "d")!.weekday, nil, "components of every day")
eq(NotificationsStore.id(ofRequest: "w\u{1F}3"), "w", "id of a request")

// Clock changes
time = at("2027-01-04T08:00:00"); zone = TimeZone(identifier: "Asia/Kathmandu")!
eq(s.scheduled().first { $0["id"] as! String == "d" }!["next"] as! Int64, ms(at("2027-01-05T09:15:00")), "repeats follow the clock")
zone = TimeZone(identifier: "Europe/London")!; time = at("2027-03-27T11:00:00")
eq(try! s.schedule(repeats("d", 10, 0, everyDay)), ms(time) + 22 * 3_600_000, "10 stays 10 when summer time starts")

// iOS's limit
reset(); s = open(); time = at("2027-01-04T08:00:00")
for n in 1...70 { _ = try! s.schedule(once(String(format: "n%02d", n), time + Double(n) * 60)) }
_ = try! s.schedule(repeats("r", 10, 0, [1, 2]))
var requests = try! s.handOver().requests
eq(requests.count, 60, "60 at most"); eq(requests["r\u{1F}2"] != nil, true, "repeats come first")
eq(requests["n58"] != nil, true, "the soonest get the rest"); eq(requests["n59"] == nil, true, "later ones wait")
eq(s.scheduled().filter { $0["isHanded"] as? Bool != true }.count, 12, "waiting"); eq(s.roomAt(), time + 60, "room after the first")
time += 5 * 60; requests = try! s.handOver().requests
eq(requests["n63"] != nil && requests["n64"] == nil, true, "waiting ones move up"); eq(requests.count, 60, "still 60")
time += 3600; eq(try! s.handOver().late.count, 2, "those that never fitted are shown late")
eq(s.roomAt(), nil, "nothing waits")

// Buttons and a broken file
try! s.setActions([["id": "message", "actions": [["id": "reply"]]]])
eq(open().actions("message")!.count, 1, "button sets are kept"); eq(open().actions("x") == nil, true, "unknown set")
try! "nope".write(to: file, atomically: true, encoding: .utf8); s = open()
_ = try! s.schedule(once("a", time + 60)); eq(open().scheduled().count, 1, "a broken file doesn't stop the app")
print(failed == 0 ? "all passed" : "\(failed) FAILED"); exit(failed == 0 ? 0 : 1)
