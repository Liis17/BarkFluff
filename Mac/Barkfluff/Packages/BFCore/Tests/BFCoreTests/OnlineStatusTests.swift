import XCTest
@testable import BFCore

final class OnlineStatusTests: XCTestCase {
    private let locale = Locale(identifier: "en_GB")
    private let now = Date(timeIntervalSince1970: 1_796_644_800) // 2026-12-07 12:00 UTC

    private var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        return calendar
    }

    func testRelativeFormatRemainsTheDefault() {
        let status = OnlineStatus.offline(lastSeen: now.addingTimeInterval(-15 * 60))
        XCTAssertEqual(status.displayText(in: locale, now: now), "Last seen 15 minutes ago")
        XCTAssertEqual(
            status.displayText(in: Locale(identifier: "ru"), now: now),
            "Был(а) 15 минут назад"
        )
    }

    func testExactTimeTodayUsesSelectedLocale() {
        let status = OnlineStatus.offline(lastSeen: now.addingTimeInterval(-15 * 60))
        XCTAssertEqual(
            status.displayText(in: locale, lastSeenFormat: .absolute, now: now, calendar: calendar),
            "Last seen at 11:45"
        )
        XCTAssertEqual(
            status.displayText(in: Locale(identifier: "ru"), lastSeenFormat: .absolute, now: now, calendar: calendar),
            "Был(а) в 11:45"
        )
    }

    func testExactTimeIncludesDateForPreviousDaysAndYears() {
        for (date, year) in [(now.addingTimeInterval(-86400), "26"), (now.addingTimeInterval(-366 * 86400), "25")] {
            let text = OnlineStatus.offline(lastSeen: date).displayText(
                in: locale, lastSeenFormat: .absolute, now: now, calendar: calendar
            )
            XCTAssertTrue(text.hasPrefix("Last seen "))
            XCTAssertFalse(text.hasPrefix("Last seen at "))
            XCTAssertTrue(text.contains("12:00"))
            XCTAssertTrue(text.contains("/20" + year) || text.contains("/" + year))
        }
    }

    func testDayBoundaryUsesLocalTimeZone() {
        // 00:15 UTC and 23:45 UTC belong to the same local day at UTC+4.
        let midnight = calendar.startOfDay(for: now)
        var localCalendar = calendar
        localCalendar.timeZone = TimeZone(secondsFromGMT: 4 * 3600)!
        let status = OnlineStatus.offline(lastSeen: midnight.addingTimeInterval(-15 * 60))
        XCTAssertEqual(
            status.displayText(
                in: locale, lastSeenFormat: .absolute,
                now: midnight.addingTimeInterval(15 * 60), calendar: localCalendar
            ),
            "Last seen at 03:45"
        )
        XCTAssertFalse(status.displayText(
            in: locale, lastSeenFormat: .absolute,
            now: midnight.addingTimeInterval(15 * 60), calendar: calendar
        ).hasPrefix("Last seen at "))
    }

    func testFormatDoesNotChangeOnlineHiddenOrUnknownStatus() {
        for format in [LastSeenFormat.relative, .absolute] {
            XCTAssertEqual(OnlineStatus.online.displayText(in: locale, lastSeenFormat: format), "Online")
            XCTAssertEqual(
                OnlineStatus.offline(lastSeen: nil).displayText(in: locale, lastSeenFormat: format),
                "Last seen a long time ago"
            )
            XCTAssertEqual(OnlineStatus.unknown.displayText(in: locale, lastSeenFormat: format), "")
        }
    }
}
