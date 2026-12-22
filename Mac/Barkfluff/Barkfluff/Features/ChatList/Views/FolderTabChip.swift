//
//  FolderTabChip.swift
//  Barkfluff
//
//  Чип-таб папки чатов над списком чатов (Mac).
//

import SwiftUI
import BFCore

struct FolderTabChip: View {
    let icon: String
    let title: String
    let unreadCount: Int
    let isSelected: Bool
    let compact: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if !icon.isEmpty {
                    Text(icon).font(.system(size: 14))
                } else {
                    Image(systemName: "tray.full.fill")
                        .font(.body)
                }

                if !compact {
                    Text(title)
                        .font(isSelected ? .body.bold() : .body)
                        .lineLimit(1)
                }

                if unreadCount > 0 {
                    Text(unreadCount, format: .number)
                        .monospacedDigit()
                        .font(.body.bold())
                }
            }
            .padding(.horizontal, 10)
            .frame(height: 30)
            .foregroundStyle(isSelected ? Color.accentColor : Color.secondary)
            .background(isSelected ? Color.accentColor.opacity(0.12) : .clear,
                        in: RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
        }
        .accessibilityLabel(Text(title))
        .accessibilityValue(Text(unreadCount, format: .number))
        .help(title)
        .buttonStyle(.plain)
    }
}

struct ChatFolderTabsBar: View {
    let folders: [ChatFolder]
    let selectedFolderID: String?
    let allChatsUnread: Int
    let unreadByFolder: (ChatFolder) -> Int
    let compact: Bool
    let onSelect: (String?) -> Void

    var body: some View {
        if folders.isEmpty {
            EmptyView()
        } else {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    FolderTabChip(
                        icon: "",
                        title: String(localized: "chat_list.folder.all"),
                        unreadCount: allChatsUnread,
                        isSelected: selectedFolderID == nil,
                        compact: compact,
                        action: { onSelect(nil) }
                    )
                    ForEach(folders) { folder in
                        FolderTabChip(
                            icon: folder.icon,
                            title: folder.name.isEmpty ? String(localized: "chat_list.folder.untitled") : folder.name,
                            unreadCount: unreadByFolder(folder),
                            isSelected: selectedFolderID == folder.id,
                            compact: compact,
                            action: { onSelect(folder.id) }
                        )
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
            }
        }
    }
}
