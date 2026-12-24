//
//  FolderChatPickerView.swift
//  Barkfluff
//
//  Экран мульти-выбора чатов для папки (Mac).
//

import SwiftUI
import BFCore

struct FolderChatPickerView: View {
    @Environment(DependencyContainer.self) private var container
    @Environment(\.dismiss) private var dismiss

    @Binding var selectedChatIDs: Set<String>

    @State private var chats: [Chat] = []
    @State private var isLoading: Bool = false
    @State private var errorMessage: String?
    @State private var searchText: String = ""

    var body: some View {
        VStack(spacing: 0) {
            if isLoading && chats.isEmpty {
                HStack { Spacer(); ProgressView(); Spacer() }
                    .frame(maxHeight: .infinity)
            } else if let errorMessage {
                ContentUnavailableView {
                    Label("settings.chat_folders.picker.title", systemImage: "bubble.left.and.bubble.right")
                } description: {
                    Text(errorMessage)
                } actions: {
                    Button("common.retry") { Task { await load() } }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                List {
                    ForEach(filteredChats, id: \.id) { chat in
                        Button {
                            toggle(chatID: chat.id)
                        } label: {
                            HStack {
                                Image(systemName: selectedChatIDs.contains(chat.id) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(selectedChatIDs.contains(chat.id) ? Color.accentColor : .secondary)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(chat.title.isEmpty
                                         ? String(localized: "common.chat")
                                         : chat.title)
                                        .foregroundStyle(.primary)
                                    if chat.isGroupChat {
                                        Text("settings.chat_folders.picker.group_members \(chat.members.count)")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .listStyle(.inset)
                .searchable(text: $searchText, prompt: Text("settings.chat_folders.picker.search"))
            }
        }
        .navigationTitle(selectedChatIDs.isEmpty
            ? Text("settings.chat_folders.picker.title")
            : Text("settings.chat_folders.picker.selected \(selectedChatIDs.count)"))
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("common.done") { dismiss() }
                    .keyboardShortcut(.return, modifiers: [.command])
            }
        }
        .task { await load() }
    }

    private var filteredChats: [Chat] {
        guard !searchText.isEmpty else { return chats }
        return chats.filter { $0.title.localizedCaseInsensitiveContains(searchText) }
    }

    private func toggle(chatID: String) {
        if selectedChatIDs.contains(chatID) {
            selectedChatIDs.remove(chatID)
        } else {
            selectedChatIDs.insert(chatID)
        }
    }

    private func load() async {
        errorMessage = nil
        let cached = (try? await container.localChatRepository.loadCachedChats()) ?? []
        if !cached.isEmpty {
            chats = cached
        }
        isLoading = true
        defer { isLoading = false }
        do {
            let page = try await container.chatService.listChats(offset: 0, size: 200)
            chats = page.items
        } catch {
            if chats.isEmpty {
                errorMessage = String(localized: "settings.chat_folders.picker.load_failed")
            }
        }
    }
}
