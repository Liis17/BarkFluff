//
//  OnlineStatus.swift
//  BFCore
//
//  Статус пользователя в сети
//

import Foundation

public enum LastSeenFormat: String, Sendable {
    case relative
    case absolute

    public static let preferenceKey = "presence.lastSeenFormat"
}

/// Статус пользователя в сети
public enum OnlineStatus: Sendable, Equatable, Hashable {
    case online
    /// `lastSeen == nil` означает offline без известного времени последнего визита
    case offline(lastSeen: Date?)
    case unknown

    /// Пользователь сейчас онлайн
    public var isOnline: Bool {
        if case .online = self { return true }
        return false
    }

    /// Человекочитаемая строка для UI (системная локаль).
    public var displayText: String { displayText(in: .current) }

    /// Человекочитаемая строка для UI с явной локалью (для реактивного UI).
    public func displayText(
        in locale: Locale,
        lastSeenFormat: LastSeenFormat = .relative,
        now: Date = Date(),
        calendar: Calendar = .current
    ) -> String {
        let bundle = Self.localizedBundle(for: locale)
        switch self {
        case .online:
            return String(localized: "bfcore.online.online", bundle: bundle, locale: locale)
        case .offline(let lastSeen):
            guard let lastSeen else {
                return String(localized: "bfcore.online.last_seen_unknown", bundle: bundle, locale: locale)
            }
            if lastSeenFormat == .absolute {
                let formatter = DateFormatter()
                formatter.locale = locale
                formatter.calendar = calendar
                formatter.timeZone = calendar.timeZone
                formatter.timeStyle = .short
                if calendar.isDate(lastSeen, inSameDayAs: now) {
                    return String(localized: "bfcore.online.last_seen_time \(formatter.string(from: lastSeen))", bundle: bundle, locale: locale)
                }
                formatter.dateStyle = .short
                return String(localized: "bfcore.online.last_seen_date \(formatter.string(from: lastSeen))", bundle: bundle, locale: locale)
            }
            return Self.formatLastSeen(lastSeen, locale: locale, now: now, bundle: bundle)
        case .unknown:
            return ""
        }
    }

    private static func localizedBundle(for locale: Locale) -> Bundle {
        // String(localized:locale:) uses locale for formatting, not bundle language selection.
        let localization = Bundle.preferredLocalizations(
            from: Bundle.module.localizations, forPreferences: [locale.identifier]
        ).first
        guard let localization,
              let url = Bundle.module.url(forResource: localization, withExtension: "lproj"),
              let bundle = Bundle(url: url) else {
            return .module
        }
        return bundle
    }

    /// Форматирование "Был(а) N минут назад" и т.д.
    private static func formatLastSeen(_ date: Date, locale: Locale, now: Date, bundle: Bundle) -> String {
        let interval = now.timeIntervalSince(date)

        if interval < 60 {
            return String(localized: "bfcore.online.last_seen_just_now", bundle: bundle, locale: locale)
        } else if interval < 3600 {
            let minutes = Int(interval / 60)
            return String(localized: "bfcore.online.last_seen_minutes \(minutes)", bundle: bundle, locale: locale)
        } else if interval < 86400 {
            let hours = Int(interval / 3600)
            return String(localized: "bfcore.online.last_seen_hours \(hours)", bundle: bundle, locale: locale)
        } else if interval < 604800 {
            let days = Int(interval / 86400)
            return String(localized: "bfcore.online.last_seen_days \(days)", bundle: bundle, locale: locale)
        } else {
            let formatter = DateFormatter()
            formatter.dateStyle = .short
            formatter.timeStyle = .short
            formatter.locale = locale
            return String(localized: "bfcore.online.last_seen_date \(formatter.string(from: date))", bundle: bundle, locale: locale)
        }
    }
}
