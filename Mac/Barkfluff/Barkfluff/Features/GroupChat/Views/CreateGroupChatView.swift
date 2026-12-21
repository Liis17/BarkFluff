import SwiftUI
import BFCore

struct CreateGroupChatView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(DependencyContainer.self) private var container
    @Environment(AppCoordinator.self) private var coordinator
    @State private var model = GroupChatViewModel()

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("group_chat.create.title").font(.title.bold())
            TextField("group_chat.create.name_placeholder", text: $model.title)
                .controlSize(.large)
            HStack {
                Text("group_chat.members.title").bold()
                Text(model.members.count, format: .number).foregroundStyle(.secondary)
            }
            if !model.members.isEmpty {
                ScrollView(.horizontal) {
                    HStack(spacing: 12) {
                        ForEach(model.members) { user in
                            Button { model.toggle(user) } label: {
                                HStack(spacing: 8) {
                                    AvatarView(imageURL: user.profilePicturePreviewURL,
                                               initials: user.initials, size: 30)
                                    Text(user.displayName).lineLimit(1)
                                    Image(systemName: "xmark.circle.fill")
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .buttonStyle(.plain)
                            .help(user.displayName)
                        }
                    }
                }
            }
            PeoplePicker(selectedIDs: Set(model.members.map(\.id)), select: model.toggle)
            if let error = model.errorMessage {
                Text(error).foregroundStyle(.red).textSelection(.enabled)
            }
            HStack {
                if model.isCreating { ProgressView().controlSize(.small) }
                Spacer()
                Button("common.cancel") { dismiss() }.keyboardShortcut(.cancelAction)
                Button("group_chat.create.create_button") {
                    Task {
                        guard let chat = await model.create(using: container.chatService) else { return }
                        coordinator.chatListViewModel?.insertCreatedGroup(chat)
                        coordinator.selectedChat = chat
                        dismiss()
                    }
                }
                .buttonStyle(.borderedProminent)
                .disabled(!model.canCreate)
            }
        }
        .padding(24)
        .frame(width: 480, height: 570)
        .disabled(model.isCreating)
        .interactiveDismissDisabled(model.isCreating)
    }
}
