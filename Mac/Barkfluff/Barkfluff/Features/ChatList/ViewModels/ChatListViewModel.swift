//
//  ChatListViewModel.swift
//  Barkfluff
//
//  ViewModel для списка чатов
//

import SwiftUI
import Observation
import BFCore
import class BFNetworking.MessagesRepository

@Observable
final class ChatListViewModel {
    var chats: [Chat] = []
    var isLoading = false
    /// Идёт фоновый запрос к серверу при уже показанном кэше
    /// (stale-while-revalidate). Используется для индикатора «Обновление…».
    var isRefreshing = false
    var errorMessage: String?
    /// Последняя ревалидация с сервера упала по сети, но в UI остался валидный кеш.
    /// Используется для ненавязчивого «оффлайн»-баннера поверх списка.
    var isOffline = false
    var unreadOnly = false {
        didSet { applyFilter() }
    }
    var searchText = ""
    var searchResults: [User] = []
    var isSearching = false

    /// Замыкание для проверки, открыт ли чат сейчас (активный)
    var isActiveChatChecker: ((String) -> Bool)?

    /// Папки чатов пользователя (по возрастанию sortOrder). Пустой массив — нет папок.
    var folders: [ChatFolder] = []

    /// ID выбранной папки или nil = таб «Все чаты».
    var selectedFolderID: String? = nil

    /// Не показывать чаты, входящие в папки, на табе «Все чаты» (синхронизируется из @AppStorage).
    var excludeFolderChatsFromAll: Bool = false {
        didSet {
            if oldValue != excludeFolderChatsFromAll { applyFilter() }
        }
    }

    private var allChats: [Chat] = []
    private var totalCount: Int32 = 0
    var currentUserID: Int64 = 0

    private let messagesRepository: MessagesRepository
    private(set) var updatingChats: [String: Task<Void, Never>] = [:]
    var actionError: String?
    private let chatService: ChatServiceProtocol
    private let chatFolderService: ChatFolderServiceProtocol?
    private let userService: UserServiceProtocol
    private let updatesService: UpdatesServiceProtocol
    private let onlineStatusService: OnlineStatusServiceProtocol
    private let localChatRepository: LocalChatRepository?

    private var newMessagesTask: Task<Void, Never>?
    private var readEventsTask: Task<Void, Never>?
    private var editedMessagesTask: Task<Void, Never>?
    private var deletedMessagesTask: Task<Void, Never>?
    private var connectionEventsTask: Task<Void, Never>?
    private var searchTask: Task<Void, Never>?
    /// Текущая фоновая ревалидация чатов с сервера — чтобы не запускать параллельно несколько.
    private var revalidateTask: Task<Void, Never>?

    init(
        chatService: ChatServiceProtocol,
        messagesRepository: MessagesRepository,
        userService: UserServiceProtocol,
        updatesService: UpdatesServiceProtocol,
        onlineStatusService: OnlineStatusServiceProtocol,
        currentUserID: Int64,
        localChatRepository: LocalChatRepository? = nil,
        chatFolderService: ChatFolderServiceProtocol? = nil
    ) {
        self.chatService = chatService
        self.messagesRepository = messagesRepository
        self.userService = userService
        self.updatesService = updatesService
        self.onlineStatusService = onlineStatusService
        self.currentUserID = currentUserID
        self.localChatRepository = localChatRepository
        self.chatFolderService = chatFolderService
    }

    // MARK: - Loading

    /// Стартовая загрузка чатов. Не блокирует UI: показывает кеш сразу
    /// (если есть) и запускает фоновую ревалидацию с сервера.
    /// Возвращает управление как только готов первый кадр для отрисовки.
    func loadChats() async {
        errorMessage = nil

        // 1. Stale: отображаем кешированные чаты сразу, до сетевого запроса.
        if allChats.isEmpty, let local = localChatRepository,
           let cached = try? await local.loadCachedChats(), !cached.isEmpty {
            allChats = cached
            applyFilter()
        }

        // 2. Revalidate в фоне — не задерживаем лоадер на сетевой пагинации.
        startRevalidate()
    }

    /// Ревалидация чатов с сервера (вся пагинация). Используется при reconnect,
    /// при удалении/новых чатах и при pull-to-refresh.
    func revalidateChats() async {
        if let existing = revalidateTask {
            await existing.value
            return
        }
        let task = Task { [weak self] in
            await self?.performRevalidate()
            self?.revalidateTask = nil
        }
        revalidateTask = task
        await task.value
    }

    /// Запустить ревалидацию в фоне без ожидания результата.
    private func startRevalidate() {
        guard revalidateTask == nil else { return }
        revalidateTask = Task { [weak self] in
            await self?.performRevalidate()
            self?.revalidateTask = nil
        }
    }

    private func performRevalidate() async {
        let hasCachedData = !allChats.isEmpty
        if hasCachedData {
            isRefreshing = true
        } else {
            isLoading = true
        }
        defer {
            isLoading = false
            isRefreshing = false
        }

        do {
            var accumulated: [Chat] = []
            var result = try await chatService.listChats(offset: 0, size: PaginationHelper.defaultChatsPageSize)
            accumulated.append(contentsOf: result.items)
            totalCount = result.totalCount

            while result.hasMore {
                let nextResult = try await chatService.listChats(
                    offset: result.nextOffset,
                    size: PaginationHelper.defaultChatsPageSize
                )
                accumulated.append(contentsOf: nextResult.items)
                totalCount = nextResult.totalCount
                result = nextResult
            }

            allChats = accumulated
            applyFilter()
            isOffline = false
            errorMessage = nil

            if let local = localChatRepository {
                try? await local.replaceAll(accumulated)
            }

            let userIDs = collectUserIDsFromChats()
            await onlineStatusService.start(initialUserIDs: userIDs)
        } catch {
            if allChats.isEmpty {
                errorMessage = error.localizedDescription
                isOffline = false
            } else {
                isOffline = true
            }
        }
    }

    func loadMoreChats() async {
        guard !isLoading, Int32(allChats.count) < totalCount else { return }

        let offset = PaginationHelper.calculateOffset(currentCount: allChats.count, pageSize: PaginationHelper.defaultChatsPageSize)

        do {
            let result = try await chatService.listChats(offset: offset, size: PaginationHelper.defaultChatsPageSize)
            let newChats = result.items
            allChats.append(contentsOf: newChats)
            totalCount = result.totalCount
            applyFilter()

            // Tracking новых юзеров делают ChatRowView через .task(id:) когда
            // их строки появляются в SwiftUI List — отдельная регистрация не нужна.
        } catch {
            // Silently fail for pagination
        }
    }

    func refresh() async {
        await revalidateChats()
        await loadFolders()
    }

    // MARK: - Folders

    /// Stale-while-revalidate загрузка папок. Не блокирует UI: показывает кеш
    /// сразу и запускает сетевую ревалидацию в фоне.
    func loadFolders() async {
        guard let service = chatFolderService else { return }

        let cached = await service.loadCached()
        if !cached.isEmpty && folders.isEmpty {
            folders = cached
            sanitizeSelectedFolder()
            applyFilter()
        }

        Task { [weak self] in
            guard let self else { return }
            do {
                let refreshed = try await service.refresh()
                await MainActor.run {
                    self.folders = refreshed
                    self.sanitizeSelectedFolder()
                    self.applyFilter()
                }
            } catch {
                // Молча — кешированные папки (если были) останутся в UI.
            }
        }
    }

    func selectFolder(_ id: String?) {
        guard selectedFolderID != id else { return }
        selectedFolderID = id
        applyFilter()
    }

    func unreadCount(for folder: ChatFolder?) -> Int {
        if let folder {
            let allowed = Set(folder.chatIDs)
            return allChats.reduce(0) { $1.id.isEmpty || !allowed.contains($1.id) ? $0 : $0 + Int($1.unreadCount) }
        }
        if excludeFolderChatsFromAll && !folders.isEmpty {
            let inFolders = Set(folders.flatMap { $0.chatIDs })
            return allChats.reduce(0) { inFolders.contains($1.id) ? $0 : $0 + Int($1.unreadCount) }
        }
        return allChats.reduce(0) { $0 + Int($1.unreadCount) }
    }

    private func sanitizeSelectedFolder() {
        if let id = selectedFolderID, !folders.contains(where: { $0.id == id }) {
            selectedFolderID = nil
        }
    }

    // MARK: - Real-time Updates

    func startListeningForUpdates() async {
        await updatesService.start()

        newMessagesTask = Task { [weak self] in
            guard let self else { return }
            let stream = await self.updatesService.getNewMessagesStream()
            for await event in stream {
                await MainActor.run {
                    self.handleNewMessage(event)
                }
            }
        }

        readEventsTask = Task { [weak self] in
            guard let self else { return }
            let stream = await self.updatesService.getReadEventsStream()
            for await event in stream {
                await MainActor.run {
                    self.handleMessageRead(event)
                }
            }
        }

        editedMessagesTask = Task { [weak self] in
            guard let self else { return }
            let stream = await self.updatesService.getEditedMessagesStream()
            for await event in stream {
                await MainActor.run {
                    self.handleEditedMessage(event)
                }
            }
        }

        deletedMessagesTask = Task { [weak self] in
            guard let self else { return }
            let stream = await self.updatesService.getDeletedMessagesStream()
            for await event in stream {
                await MainActor.run {
                    self.handleDeletedMessage(event)
                }
            }
        }

        connectionEventsTask = Task { [weak self] in
            guard let self else { return }
            let stream = await self.updatesService.getConnectionEventsStream()
            for await event in stream {
                await MainActor.run {
                    self.handleConnectionEvent(event)
                }
            }
        }
    }

    func stopListeningForUpdates() {
        for task in updatingChats.values { task.cancel() }
        newMessagesTask?.cancel()
        readEventsTask?.cancel()
        editedMessagesTask?.cancel()
        deletedMessagesTask?.cancel()
        connectionEventsTask?.cancel()
        newMessagesTask = nil
        readEventsTask = nil
        editedMessagesTask = nil
        deletedMessagesTask = nil
        connectionEventsTask = nil
    }

    // MARK: - Online Status

    /// Собрать ID пользователей из DM чатов (для warmup кеша при старте).
    private func collectUserIDsFromChats() -> [Int64] {
        allChats.compactMap { chat -> Int64? in
            guard !chat.isGroupChat else { return nil }
            return chat.otherUserID(excluding: currentUserID)
        }
    }

    // MARK: - Event Handling

    private func handleNewMessage(_ event: BFCore.NewMessageEvent) {
        if let index = allChats.firstIndex(where: { $0.id == event.chatID }) {
            allChats[index].lastMessage = event.message
            // Увеличиваем unreadCount только если сообщение НЕ от текущего пользователя
            // И чат НЕ открыт сейчас (активный чат)
            if event.message.senderID != currentUserID && !isChatActive(event.chatID) {
                allChats[index].unreadCount += 1
            }
            applyFilter()
        } else {
            // Новый чат — перезагружаем список чатов. Tracking нового
            // собеседника произойдёт автоматически когда его row появится в List.
            Task { await revalidateChats() }
        }
    }

    /// Проверить, открыт ли чат сейчас (активный)
    private func isChatActive(_ chatID: String) -> Bool {
        return isActiveChatChecker?(chatID) ?? false
    }

    private func handleConnectionEvent(_ event: BFCore.UpdatesConnectionEvent) {
        switch event {
        case .reconnected:
            Task {
                await revalidateChats()
                await loadFolders()
            }
        case .connectionLost:
            break
        }
    }

    private func handleMessageRead(_ event: BFCore.MessageReadEvent) {
        if let index = allChats.firstIndex(where: { $0.id == event.chatID }) {
            if var msg = allChats[index].lastMessage, msg.id == event.messageID {
                msg.readBy = event.readBy
                allChats[index].lastMessage = msg
            }
            // If current user read, zero unread
            if event.readBy.contains(currentUserID) {
                allChats[index].unreadCount = 0
                allChats[index].markedUnread = false
            }
            applyFilter()
        }
    }

    private func handleEditedMessage(_ event: BFCore.MessageEditedEvent) {
        guard let index = allChats.firstIndex(where: { $0.id == event.chatID }) else { return }
        // Обновляем превью lastMessage только если это именно последнее сообщение чата.
        if let last = allChats[index].lastMessage, last.id == event.message.id {
            allChats[index].lastMessage = event.message
            applyFilter()
        }
    }

    private func handleDeletedMessage(_ event: BFCore.MessageDeletedEvent) {
        guard let index = allChats.firstIndex(where: { $0.id == event.chatID }) else { return }
        if let last = allChats[index].lastMessage, last.id == event.messageID {
            // Перезагружаем чаты — backend вернёт актуальный last_message.
            Task { await self.revalidateChats() }
        }
    }

    // MARK: - Mark as Read

    func insertCreatedGroup(_ chat: Chat) {
        allChats.removeAll { $0.id == chat.id }
        allChats.insert(chat, at: 0)
        searchText = ""
        onSearchTextChanged()
        selectedFolderID = nil
        unreadOnly = false
    }

    func markChatAsReadLocally(chatID: String) {
        if let index = allChats.firstIndex(where: { $0.id == chatID }) {
            allChats[index].unreadCount = 0
            if let pending = updatingChats[chatID] {
                Task { [weak self] in
                    await pending.value
                    guard !pending.isCancelled else { return }
                    self?.clearManualMarkIfNeeded(chatID)
                }
            } else if allChats[index].markedUnread {
                changeState(chatID, .markUnread(false))
            }
            applyFilter()
        }
    }

    /// Обновить последнее сообщение в чате (вызывается при отправке сообщения)
    func updateLastMessage(chatID: String, message: BFCore.Message) {
        if let index = allChats.firstIndex(where: { $0.id == chatID }) {
            allChats[index].lastMessage = message
            applyFilter()
        }
    }

    // MARK: - Open Conversation

    /// Открыть диалог с пользователем из результатов поиска
    func openConversation(with user: User, coordinator: AppCoordinator) async throws {
        let chat: Chat
        if let existing = allChats.first(where: {
            !$0.isGroupChat && $0.otherUserID(excluding: currentUserID) == user.id
        }) {
            chat = existing
        } else if let chatID = try await chatService.getPersonChatId(userID: user.id) {
            chat = Chat(
                id: chatID,
                title: user.displayName,
                pictureURL: user.profilePicturePreviewURL,
                isGroupChat: false,
                members: [
                    ChatMember(
                        userID: user.id,
                        username: user.username,
                        firstName: user.firstName,
                        lastName: user.lastName,
                        profilePictureURL: user.profilePicturePreviewURL,
                        role: .member
                    )
                ]
            )
        } else {
            chat = Chat.newConversationPlaceholder(with: user)
        }
        searchText = ""
        onSearchTextChanged()
        coordinator.selectedChat = chat
    }

    private func clearManualMarkIfNeeded(_ chatID: String) {
        if allChats.contains(where: { $0.id == chatID && $0.markedUnread }) {
            changeState(chatID, .markUnread(false))
        }
    }

    enum ListChange {
        case pin(Bool)
        case markUnread(Bool)
    }

    func changeState(_ chatID: String, _ change: ListChange) {
        guard updatingChats[chatID] == nil else { return }
        updatingChats[chatID] = Task {
            defer { updatingChats[chatID] = nil }
            do {
                switch change {
                case .pin(let value):
                    try await messagesRepository.setChatPinned(chatID: chatID, pinned: value)
                case .markUnread(let value):
                    try await messagesRepository.setChatMarkedUnread(chatID: chatID, markedUnread: value)
                }
                await revalidateTask?.value
                guard !Task.isCancelled, let index = allChats.firstIndex(where: { $0.id == chatID }) else { return }
                switch change {
                case .pin(let value): allChats[index].pinnedAt = value ? Date() : nil
                case .markUnread(let value): allChats[index].markedUnread = value
                }
                applyFilter()
                try? await localChatRepository?.upsertChats([allChats[index]])
            } catch {
                actionError = error.localizedDescription
            }
        }
    }

    // MARK: - Search

    func onSearchTextChanged() {
        searchTask?.cancel()

        if searchText.isEmpty {
            searchResults = []
            isSearching = false
            applyFilter()
            return
        }

        applyFilter()

        guard searchText.count >= 3 else {
            searchResults = []
            isSearching = false
            return
        }

        isSearching = true
        let query = searchText
        searchTask = Task { [weak self] in
            guard let self else { return }
            try? await Task.sleep(for: .milliseconds(300))
            guard !Task.isCancelled else { return }

            do {
                let result = try await self.userService.searchUsers(
                    query: query,
                    offset: 0,
                    size: PaginationHelper.defaultSearchPageSize
                )
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    self.searchResults = result.items.filter { $0.id != self.currentUserID }
                    self.isSearching = false
                }
            } catch {
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    self.isSearching = false
                }
            }
        }
    }

    // MARK: - Private

    private func applyFilter() {
        let base: [Chat]
        if let selectedFolderID, let folder = folders.first(where: { $0.id == selectedFolderID }) {
            let allowed = Set(folder.chatIDs)
            base = allChats.filter { allowed.contains($0.id) }
        } else if excludeFolderChatsFromAll && !folders.isEmpty {
            let inFolders = Set(folders.flatMap { $0.chatIDs })
            base = allChats.filter { !inFolders.contains($0.id) }
        } else {
            base = allChats
        }

        let filtered = base.filter {
            (!unreadOnly || $0.hasUnread || $0.markedUnread) &&
                (searchText.isEmpty || $0.title.localizedCaseInsensitiveContains(searchText))
        }
        chats = filtered.sorted { lhs, rhs in
            if lhs.pinnedAt != rhs.pinnedAt {
                return (lhs.pinnedAt ?? .distantPast) > (rhs.pinnedAt ?? .distantPast)
            }
            let lhsDate = lhs.lastMessage?.sentAt ?? .distantPast
            let rhsDate = rhs.lastMessage?.sentAt ?? .distantPast
            return lhsDate > rhsDate
        }
    }
}
