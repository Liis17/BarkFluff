namespace BarkFluff.Users.Domain;

public class Privacy
{
    public long Id { get; set; }

    public long UserId { get; set; }

    public User User { get; set; }

    public bool ProfileVisibleOnSite { get; set; } = true;

    public ProfileFieldVisibility AvatarVisibility { get; set; } = ProfileFieldVisibility.All;

    public ProfileFieldVisibility BioVisibility { get; set; } = ProfileFieldVisibility.All;

    public ProfileFieldVisibility EmailVisibility { get; set; } = ProfileFieldVisibility.None;

    public bool SearchVisible { get; set; } = true;

    public ProfileFieldVisibility OnlineVisibility { get; set; } = ProfileFieldVisibility.All;

    // Запретить входящие федеративные DM (этап 2.5, docs/rearch/05-chat-replication.md). Действует
    // только на СОЗДАНИЕ новых fed-чатов — существующие продолжают получать сообщения.
    public bool DenyFederatedDm { get; set; } = false;

    // Кто может добавлять пользователя в групповые чаты (CreateGroupChat, AddUser). FRIENDS трактуется как NONE.
    public ProfileFieldVisibility GroupInvitePermission { get; set; } = ProfileFieldVisibility.All;

    // Кто может создавать с пользователем приватный чат (CreatePrivateChat).
    public ProfileFieldVisibility PrivateChatPermission { get; set; } = ProfileFieldVisibility.All;

    // Кто может отправлять пользователю приглашения в секретный чат (SendSecretChatInvite, SendSecretChatUserInvite).
    public ProfileFieldVisibility SecretChatPermission { get; set; } = ProfileFieldVisibility.All;
}
