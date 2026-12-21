import SwiftUI
import BFCore

@Observable
final class UserSearchViewModel {
    var query = ""
    private(set) var results: [User] = []
    private(set) var isLoading = false
    private(set) var errorMessage: String?

    func search(using service: UserServiceProtocol, excluding currentUserID: Int64) async {
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        results = []
        errorMessage = nil
        isLoading = !text.isEmpty
        guard isLoading else { return }
        do {
            try await Task.sleep(for: .milliseconds(300))
            let page = try await service.searchUsers(query: text, offset: 0, size: 20)
            try Task.checkCancellation()
            results = page.items.filter { $0.id != currentUserID }
        } catch {
            guard !Task.isCancelled else { return }
            errorMessage = error.localizedDescription
        }
        isLoading = false
    }
}
