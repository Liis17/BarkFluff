import SwiftUI
import BFCore

struct UserSearchView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(AppCoordinator.self) private var coordinator
    @State private var errorMessage: String?
    @State private var opening = false

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("chat_list.compose").font(.title.bold())
            PeoplePicker { user in
                guard !opening, let list = coordinator.chatListViewModel else { return }
                opening = true
                Task {
                    do {
                        try await list.openConversation(with: user, coordinator: coordinator)
                        dismiss()
                    } catch {
                        errorMessage = error.localizedDescription
                        opening = false
                    }
                }
            }
            if let errorMessage { Text(errorMessage).foregroundStyle(.red) }
            HStack {
                if opening { ProgressView().controlSize(.small) }
                Spacer()
                Button("common.cancel") { dismiss() }
                    .keyboardShortcut(.cancelAction)
            }
        }
        .padding(24)
        .frame(width: 440, height: 480)
        .disabled(opening)
        .interactiveDismissDisabled(opening)
    }
}

struct PeoplePicker: View {
    @Environment(DependencyContainer.self) private var container
    @State private var search = UserSearchViewModel()
    @State private var retry = false
    @FocusState private var focused: Bool
    var selectedIDs: Set<Int64>? = nil
    var select: (User) -> Void

    var body: some View {
        HStack {
            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
            TextField("user_search.prompt", text: $search.query)
                .textFieldStyle(.plain)
                .focused($focused)
            if !search.query.isEmpty {
                Button { search.query = "" } label: {
                    Image(systemName: "xmark.circle.fill")
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text("common.clear"))
            }
        }
        .padding(10)
        .background(.quaternary, in: RoundedRectangle(cornerRadius: 10))
        .onAppear { focused = true }
        .task(id: [search.query, String(retry), String(container.currentUserID)]) {
            guard container.currentUserID != 0 else { return }
            await search.search(using: container.userService, excluding: container.currentUserID)
        }

        Group {
            if container.currentUserID == 0 {
                ContentUnavailableView {
                    Label("chat_list.offline_banner", systemImage: "person.crop.circle.badge.exclamationmark")
                } actions: {
                    Button("common.retry") { Task { await container.revalidateCurrentUser() } }
                }
            } else if search.isLoading {
                ProgressView()
            } else if let error = search.errorMessage {
                ContentUnavailableView {
                    Label("user_search.title", systemImage: "wifi.exclamationmark")
                } description: {
                    Text(error)
                } actions: {
                    Button("common.retry") { retry.toggle() }
                }
            } else if search.query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                ContentUnavailableView("user_search.idle.title", systemImage: "person.2",
                                       description: Text("user_search.idle.description"))
            } else if search.results.isEmpty {
                ContentUnavailableView("user_search.empty.title", systemImage: "person.slash",
                                       description: Text("user_search.empty.description"))
            } else {
                List(search.results) { user in
                    Button { select(user) } label: {
                        UserSearchRowView(user: user, selected: selectedIDs?.contains(user.id))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .listRowSeparator(.hidden)
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
