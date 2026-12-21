import XCTest
@testable import BFCore

final class ChatListStateTests: XCTestCase {
    @MainActor
    func testGroupRequiresTitleAndDistinctMembers() async {
        let model = GroupChatViewModel()
        let user = User(id: 7, firstName: "A", lastName: "", username: "a", registrationDate: .now)
        model.title = "  \n "
        model.toggle(user)
        XCTAssertFalse(model.canCreate)
        model.title = "  Project  "
        XCTAssertEqual(model.trimmedTitle, "Project")
        XCTAssertTrue(model.canCreate)
        var updated = user
        updated.firstName = "Alex"
        model.toggle(updated)
        XCTAssertTrue(model.members.isEmpty)
        XCTAssertFalse(model.canCreate)
    }

    func testCachedChatUsesSQLiteColumnNamesAndPreservesManualMarkWithoutMessages() throws {
        let record = CachedChatRecord(
            id: "chat", title: "Study", isGroup: true, unreadCount: 0,
            updatedAt: 1, pinnedAt: 123.5, markedUnread: true
        )
        let data = try JSONEncoder().encode(record)
        let columns = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(columns["pinned_at"] as? Double, 123.5)
        XCTAssertEqual(columns["marked_unread"] as? Bool, true)
        XCTAssertEqual(columns["unread_count"] as? Int, 0)
        XCTAssertEqual(try JSONDecoder().decode(CachedChatRecord.self, from: data), record)
    }
}
