//
//  OnlineStatusText.swift
//  Barkfluff
//
//  Текстовый компонент для отображения статуса "В сети" / "Был(а) N мин. назад"
//

import SwiftUI
import BFCore

/// Текстовый компонент для отображения статуса "В сети" / "Был(а) N мин. назад"
struct OnlineStatusText: View {
    let status: OnlineStatus
    @Environment(\.locale) private var locale
    @AppStorage(LastSeenFormat.preferenceKey) private var lastSeenFormat: LastSeenFormat = .relative

    var body: some View {
        switch status {
        case .online:
            Text(status.displayText(in: locale, lastSeenFormat: lastSeenFormat))
                .font(.caption)
                .foregroundStyle(.green)
        case .offline:
            Text(status.displayText(in: locale, lastSeenFormat: lastSeenFormat))
                .font(.caption)
                .foregroundStyle(.secondary)
        case .unknown:
            EmptyView()
        }
    }
}

#Preview {
    VStack(alignment: .leading, spacing: 8) {
        OnlineStatusText(status: .online)
        OnlineStatusText(status: .offline(lastSeen: Date().addingTimeInterval(-60)))
        OnlineStatusText(status: .offline(lastSeen: Date().addingTimeInterval(-3600)))
        OnlineStatusText(status: .offline(lastSeen: Date().addingTimeInterval(-86400)))
        OnlineStatusText(status: .unknown)
    }
    .padding()
}
