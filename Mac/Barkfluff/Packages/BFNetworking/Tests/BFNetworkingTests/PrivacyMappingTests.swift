import XCTest
import BFProto
@testable import BFNetworking

final class PrivacyMappingTests: XCTestCase {
    func testProfileEditPreservesContactPermissions() {
        var source = Barkfluff_Users_PrivacySettings()
        source.denyFederatedDm = true
        source.groupInvitePermission = .none
        source.privateChatPermission = .friends
        source.secretChatPermission = .all
        var settings = UsersRepository.mapPrivacySettings(source)
        settings.searchVisible.toggle()
        source.searchVisible.toggle()
        XCTAssertEqual(UsersRepository.privacyProto(settings), source)
    }

    func testLegacyResponseDoesNotAddPermissions() {
        let source = Barkfluff_Users_PrivacySettings()
        XCTAssertEqual(UsersRepository.privacyProto(UsersRepository.mapPrivacySettings(source)), source)
    }
}
