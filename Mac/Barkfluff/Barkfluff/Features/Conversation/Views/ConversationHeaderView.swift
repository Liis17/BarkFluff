import SwiftUI
import BFCore

struct ConversationHeaderView: View {
    let chat: Chat
    var onlineStatus: OnlineStatus = .unknown

    @Environment(AppCoordinator.self) private var coordinator

    var body: some View {
        Button {
            coordinator.toggleProfilePanel(for: chat)
        } label: {
            HStack(spacing: 10) {
                AvatarView(
                    imageURL: chat.pictureURL,
                    initials: chat.avatarInitials,
                    size: 32,
                    isOnline: onlineStatus.isOnline,
                    showOnlineIndicator: !chat.isGroupChat
                )
                VStack(alignment: .leading, spacing: 1) {
                    Text(chat.title).font(.headline)
                    if chat.isGroupChat {
                        Text("conversation.header.group_members \(chat.members.count)")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    } else if case .unknown = onlineStatus {
                        EmptyView()
                    } else {
                        OnlineStatusText(status: onlineStatus)
                    }
                }
                .lineLimit(1)
                Image(systemName: coordinator.showProfilePanel ? "chevron.down" : "chevron.right")
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: 280)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

#Preview {
    ZStack {
        // Имитация сообщений под заголовком
        ScrollView {
            VStack(spacing: 20) {
                ForEach(0..<20, id: \.self) { i in
                    HStack {
                        if i % 2 == 0 {
                            Text("Сообщение \(i)")
                                .padding()
                                .background(Color.gray.opacity(0.2))
                                .cornerRadius(16)
                            Spacer()
                        } else {
                            Spacer()
                            Text("Сообщение \(i)")
                                .padding()
                                .background(Color.blue)
                                .foregroundColor(.white)
                                .cornerRadius(16)
                        }
                    }
                    .padding(.horizontal)
                }
            }
            .padding(.top, 150)
        }

        // Заголовок сверху
        VStack {
            ConversationHeaderView(
                chat: Chat(
                    id: "1",
                    title: "Иван Иванов",
                    isGroupChat: false,
                    members: [
                        ChatMember(
                            userID: 2,
                            username: "ivan_ivanov",
                            firstName: "Иван",
                            lastName: "Иванов",
                            role: .member
                        )
                    ]
                ),
                onlineStatus: .online
            )
            Spacer()
        }
    }
    .frame(width: 400, height: 600)
}
