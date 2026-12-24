//
//  SidebarTabBar.swift
//  Barkfluff
//
//  Панель вкладок внизу сайдбара
//

import SwiftUI

/// Панель вкладок сайдбара
struct SidebarTabBar: View {
    @Environment(AppCoordinator.self) private var coordinator
    @Environment(DependencyContainer.self) private var container

    var body: some View {
        HStack(spacing: 6) {
            // Вкладка Чаты
            SidebarTabButton(isActive: coordinator.activeTab == .chats) {
                coordinator.activeTab = .chats
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: "message.fill")
                        .font(.title3)
                        .frame(height: 22)
                    Text("navigation.tab.chats")
                        .lineLimit(1)
                }
            }

            // Вкладка Профиль (с аватаром)
            SidebarTabButton(isActive: coordinator.activeTab == .profile) {
                coordinator.activeTab = .profile
            } label: {
                HStack(spacing: 8) {
                    ProfileTabIcon(
                        avatarURL: container.currentUserAvatarURL,
                        initials: container.currentUserInitials,
                        isActive: coordinator.activeTab == .profile
                    )
                    Text("navigation.tab.profile")
                        .lineLimit(1)
                }
            }
        }
        .padding(5)
        .glassEffect(.regular, in: .rect(cornerRadius: 15))
        .padding(10)
    }
}

#Preview {
    SidebarTabBar()
        .environment(AppCoordinator())
        .environment(DependencyContainer())
}
