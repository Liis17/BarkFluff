//
//  MainSplitView.swift
//  Barkfluff
//
//  Главный split view с sidebar и detail
//

import SwiftUI
import BFCore

struct MainSplitView: View {
    @Environment(AppCoordinator.self) private var coordinator
    @Environment(DependencyContainer.self) private var container
    @State private var columnVisibility: NavigationSplitViewVisibility = .all

    var body: some View {
        NavigationSplitView(columnVisibility: $columnVisibility) {
            // Sidebar: контейнер с табами
            SidebarContainerView()
                .navigationSplitViewColumnWidth(min: 280, ideal: 320, max: 420)
        } detail: {
            // Detail: зависит от активной вкладки и выбранной категории
            switch coordinator.activeTab {
            case .chats:
                // Чаты: выбранная переписка или placeholder
                if let chat = coordinator.selectedChat {
                    ConversationView(chat: chat)
                        .navigationTitle("")
                } else {
                    ConversationWelcomeView()
                        .navigationTitle("")
                }

            case .profile:
                // Профиль: зависит от выбранной категории настроек
                SettingsCategoryView(category: coordinator.selectedSettingsCategory ?? .general)
                    .navigationTitle("")
            }
        }
        .navigationSplitViewStyle(.balanced)
        // Inspector для панели профиля
        .inspector(isPresented: Binding(
            get: { coordinator.showProfilePanel },
            set: { isPresented in
                if !isPresented {
                    coordinator.closeProfilePanel()
                }
            }
        )) {
            if let chat = coordinator.profilePanelChat {
                UserProfilePanelView(chat: chat)
                    .inspectorColumnWidth(min: 280, ideal: 320, max: 400)
            }
        }
        // Модальные окна (создание группового чата, поиск пользователей, выбор чата для пересылки)
        .sheet(item: Bindable(coordinator).presentedSheet) { sheet in
            switch sheet {
            case .createGroupChat:
                CreateGroupChatView()
            case .userSearch:
                UserSearchView()
            case .forwardMessage(let messageID, let sourceChatID):
                ForwardChatPickerView(messageID: messageID, sourceChatID: sourceChatID)
            }
        }
    }
}

struct ComposeActions: View {
    @Environment(AppCoordinator.self) private var coordinator

    var body: some View {
        Button {
            coordinator.presentedSheet = .userSearch
        } label: {
            Label("chat_list.compose", systemImage: "square.and.pencil")
        }
        Button {
            coordinator.presentedSheet = .createGroupChat
        } label: {
            Label("group_chat.create.title", systemImage: "person.2")
        }
    }
}

struct ConversationWelcomeView: View {
    @Environment(AppCoordinator.self) private var coordinator

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "bubble.left.and.bubble.right.fill")
                .symbolRenderingMode(.hierarchical)
                .font(.system(size: 64))
                .foregroundStyle(.tint)
                .accessibilityHidden(true)
            Text("chat_list.start").font(.title.bold())
            Text("main.detail.no_chat.description")
                .foregroundStyle(.secondary)
            ViewThatFits {
                HStack(spacing: 12) { ComposeActions() }
                VStack(spacing: 12) { ComposeActions() }
            }
            .buttonStyle(.glass)
            .controlSize(.large)
            .disabled(!coordinator.isConnectionReady || coordinator.chatListViewModel == nil)
            .padding(.top, 10)
        }
        .multilineTextAlignment(.center)
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background {
            RadialGradient(colors: [.accentColor.opacity(0.12), .clear],
                           center: .center, startRadius: 0, endRadius: 360)
                .ignoresSafeArea()
        }
    }
}

#Preview {
    MainSplitView()
        .environment(AppCoordinator())
        .environment(DependencyContainer())
}
