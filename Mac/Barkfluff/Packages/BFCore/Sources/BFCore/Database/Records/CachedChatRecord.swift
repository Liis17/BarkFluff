//
//  CachedChatRecord.swift
//  BFCore
//

import Foundation
import GRDB

/// Запись таблицы `cached_chat` — кеш списка чатов.
struct CachedChatRecord: Codable, FetchableRecord, PersistableRecord, Hashable {
    static let databaseTableName = "cached_chat"

    var id: String
    var title: String
    var pictureUrl: String?
    var pictureFileId: String?
    var isGroup: Bool
    var lastMessageId: Int64?
    var unreadCount: Int64
    var membersJson: Data?
    var updatedAt: Int64
    var lastMessageJson: Data?

    var pinnedAt: Double?
    var markedUnread: Bool

    enum CodingKeys: String, CodingKey {
        case id, title
        case pictureUrl = "picture_url"
        case pictureFileId = "picture_file_id"
        case isGroup = "is_group"
        case lastMessageId = "last_message_id"
        case unreadCount = "unread_count"
        case membersJson = "members_json"
        case updatedAt = "updated_at"
        case lastMessageJson = "last_message_json"
        case pinnedAt = "pinned_at"
        case markedUnread = "marked_unread"
    }

    enum Columns {
        static let id = Column(CodingKeys.id)
        static let updatedAt = Column(CodingKeys.updatedAt)
    }
}
