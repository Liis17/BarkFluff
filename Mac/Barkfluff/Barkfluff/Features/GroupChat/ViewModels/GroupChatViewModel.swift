import SwiftUI
import BFCore

@Observable
final class GroupChatViewModel {
    var title = ""
    private(set) var members: [User] = []
    private(set) var isCreating = false
    private(set) var errorMessage: String?

    var trimmedTitle: String { title.trimmingCharacters(in: .whitespacesAndNewlines) }
    var canCreate: Bool { !isCreating && !trimmedTitle.isEmpty && !members.isEmpty }

    func toggle(_ user: User) {
        if let index = members.firstIndex(where: { $0.id == user.id }) {
            members.remove(at: index)
        } else {
            members.append(user)
        }
    }

    func create(using service: ChatServiceProtocol) async -> Chat? {
        guard canCreate else { return nil }
        isCreating = true
        errorMessage = nil
        defer { isCreating = false }
        do {
            return try await service.createGroupChat(
                userIDs: members.map(\.id), title: trimmedTitle, pictureFileID: nil
            )
        } catch {
            errorMessage = error.localizedDescription
            return nil
        }
    }
}
