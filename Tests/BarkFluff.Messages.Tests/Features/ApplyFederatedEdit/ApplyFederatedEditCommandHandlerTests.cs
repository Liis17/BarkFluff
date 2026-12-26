using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.ApplyFederatedEdit;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Proto.Messages;
using BarkFluff.Shared.Exceptions.Messages;

namespace BarkFluff.Messages.Tests.Features.ApplyFederatedEdit;

public class ApplyFederatedEditCommandHandlerTests
{
    private readonly TestHelper _h = new();
    private readonly MessageQueueSender _queueSender;

    public ApplyFederatedEditCommandHandlerTests()
    {
        _queueSender = new MessageQueueSender(_h.PublishEndpointMock.Object);
    }

    private ApplyFederatedEditCommandHandler CreateHandler(string ownServer = "home.test")
    {
        return new ApplyFederatedEditCommandHandler(
            _h.DbContext,
            _h.MessagesStorage,
            _h.ChatsStorage,
            _queueSender,
            TestHelper.CreateConfiguration(ownServer),
            _h.Metrics,
            TestHelper.CreateLogger<ApplyFederatedEditCommandHandler>());
    }

    private static ApplyFederatedEditRequest BuildRequest(
        Guid chatId, Guid federatedId, string newText, string originServer, DateTime originTs)
        => new()
        {
            ChatId = chatId.ToString(),
            FederatedMessageId = federatedId.ToString(),
            NewText = newText,
            OriginServer = originServer,
            OriginTsMs = new DateTimeOffset(originTs, TimeSpan.Zero).ToUnixTimeMilliseconds(),
            EventId = Guid.NewGuid().ToString(),
        };

    [Fact]
    public async Task Handle_UnknownChat_ThrowsChatUnknownException()
    {
        var handler = CreateHandler();

        var act = async () => await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(Guid.NewGuid(), Guid.NewGuid(), "x", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        await act.Should().ThrowAsync<ChatUnknownException>();
    }

    [Fact]
    public async Task Handle_RejectedChat_ThrowsFederatedChatNotActiveException()
    {
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), Guid.NewGuid(), "remote.test", FederatedStatus.Rejected);
        var handler = CreateHandler();

        var act = async () => await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, Guid.NewGuid(), "x", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        await act.Should().ThrowAsync<FederatedChatNotActiveException>();
    }

    [Fact]
    public async Task Handle_MergedChat_ThrowsFederatedChatNotActiveException()
    {
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), Guid.NewGuid(), "remote.test", FederatedStatus.Merged);
        var handler = CreateHandler();

        var act = async () => await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, Guid.NewGuid(), "x", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        await act.Should().ThrowAsync<FederatedChatNotActiveException>();
    }

    [Fact]
    public async Task Handle_UnknownMessage_ThrowsFederatedMessageUnknownException()
    {
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), Guid.NewGuid(), "remote.test");
        var handler = CreateHandler();

        var act = async () => await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, Guid.NewGuid(), "x", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        await act.Should().ThrowAsync<FederatedMessageUnknownException>();
    }

    [Fact]
    public async Task Handle_RemoteEditsLocalAuthorMessage_ThrowsFederatedOriginMismatchException()
    {
        // Вектор (а), P2-02: чужая нода правит сообщение ЛОКАЛЬНОГО автора в нашей копии.
        var localUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, localUuid, Guid.NewGuid(), "remote.test");
        var federatedId = Guid.NewGuid();
        await _h.SeedFederatedMessage(chat.Id, federatedId, senderUuid: localUuid, senderId: 1);
        var handler = CreateHandler();

        var act = async () => await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, federatedId, "hacked", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        await act.Should().ThrowAsync<FederatedOriginMismatchException>();
    }

    [Fact]
    public async Task Handle_WrongOriginEditsOtherPeerMessage_ThrowsFederatedOriginMismatchException()
    {
        // Вектор (б), P2-02: партнёрская нода правит сообщение НЕ своего пользователя.
        var remoteUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), remoteUuid, "remote.test");
        var federatedId = Guid.NewGuid();
        await _h.SeedFederatedMessage(chat.Id, federatedId, senderUuid: remoteUuid, senderId: null);
        var handler = CreateHandler();

        var act = async () => await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, federatedId, "hacked", "attacker.test", DateTime.UtcNow)),
            CancellationToken.None);

        await act.Should().ThrowAsync<FederatedOriginMismatchException>();
    }

    [Fact]
    public async Task Handle_LegacyEditPreservesForwardAndOnlyMatchingVoice_ThenIgnoresReplayAndStaleEdit()
    {
        var remote = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), remote, "remote.test");
        var id = Guid.NewGuid();
        var now = DateTime.UtcNow;
        var message = await _h.SeedFederatedMessage(chat.Id, id, senderUuid: remote, lastChangeAt: now.AddMinutes(-2));
        var file = Guid.NewGuid().ToString();
        var wave = new byte[63];
        wave[0] = 137;
        message.Content!.Attachments =
        [
            new() { Type = MessageAttachmentType.Voice, FileId = file, OriginServer = "remote.test", VoiceWaveform = wave },
            new()
            {
                Type = MessageAttachmentType.ForwardedMessage, ForwardedText = "snapshot",
                ForwardedAttachments = [new() { FileId = file, Type = MessageAttachmentType.Voice, VoiceWaveform = wave }]
            }
        ];
        await _h.DbContext.SaveChangesAsync();
        _h.DbContext.ChangeTracker.Clear();

        var request = BuildRequest(chat.Id, id, "edited", "remote.test", now);
        request.Attachments.Add(new FederatedFileRefFlat
        {
            OriginServer = "REMOTE.test", FileId = file.ToUpperInvariant(), AttachmentType = (int)MessageAttachmentType.Voice
        });
        var otherNode = request.Attachments[0].Clone();
        otherNode.OriginServer = "other.test";
        request.Attachments.Add(otherNode);
        var otherFile = request.Attachments[0].Clone();
        otherFile.FileId = Guid.NewGuid().ToString();
        request.Attachments.Add(otherFile);
        var otherType = request.Attachments[0].Clone();
        otherType.AttachmentType = (int)MessageAttachmentType.Audio;
        request.Attachments.Add(otherType);

        var handler = CreateHandler();
        var command = new ApplyFederatedEditCommand(request);
        (await handler.Handle(command, default)).Applied.Should().BeTrue();
        (await handler.Handle(command, default)).Applied.Should().BeFalse();
        var stale = BuildRequest(chat.Id, id, "old", "remote.test", now.AddMinutes(-1));
        (await handler.Handle(new ApplyFederatedEditCommand(stale), default)).Applied.Should().BeFalse();

        _h.DbContext.ChangeTracker.Clear();
        var updated = await _h.MessagesStorage.GetByFederatedIdAsync(chat.Id, id);
        var attachments = updated!.Content!.Attachments!;
        attachments.Should().HaveCount(5);
        var preserved = attachments.Single(a => a.VoiceWaveform != null);
        preserved.OriginServer.Should().Be("REMOTE.test");
        preserved.FileId.Should().Be(file.ToUpperInvariant());
        preserved.Type.Should().Be(MessageAttachmentType.Voice);
        preserved.VoiceWaveform.Should().Equal(wave);
        attachments.Single(a => a.ForwardedText == "snapshot").ForwardedAttachments!.Single().VoiceWaveform.Should().Equal(wave);
        _h.PublishEndpointMock.Verify(
            p => p.Publish(It.IsAny<Shared.Queue.Messages.MessageEditedEvent>(), It.IsAny<CancellationToken>()), Times.Once);
    }

    [Fact]
    public async Task Handle_ValidEdit_AppliesAndPublishesEditedEvent()
    {
        var remoteUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), remoteUuid, "remote.test");
        var federatedId = Guid.NewGuid();
        await _h.SeedFederatedMessage(chat.Id, federatedId, senderUuid: remoteUuid, text: "original",
            lastChangeAt: DateTime.UtcNow.AddMinutes(-5));
        var handler = CreateHandler();

        var response = await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, federatedId, "edited", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        response.Applied.Should().BeTrue();
        var updated = await _h.MessagesStorage.GetByFederatedIdAsync(chat.Id, federatedId);
        updated!.Content!.Text.Should().Be("edited");
        updated.IsEdited.Should().BeTrue();

        _h.PublishEndpointMock.Verify(
            p => p.Publish(It.IsAny<Shared.Queue.Messages.MessageEditedEvent>(), It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task Handle_DelayedEditAfterReadStillWinsContentLww()
    {
        var remoteUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), remoteUuid, "remote.test");
        var federatedId = Guid.NewGuid();
        var contentChangeAt = DateTime.UtcNow.AddMinutes(-5);
        var delayedEditAt = DateTimeOffset.FromUnixTimeMilliseconds(
            new DateTimeOffset(contentChangeAt.AddSeconds(1), TimeSpan.Zero).ToUnixTimeMilliseconds()).UtcDateTime;
        var message = await _h.SeedFederatedMessage(chat.Id, federatedId, senderUuid: remoteUuid,
            text: "original", lastChangeAt: contentChangeAt);
        await _h.MessagesStorage.MarkChatMessagesAsReadUpToWithOutboxAsync(chat.Id, message.Id, 1);

        var response = await CreateHandler().Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, federatedId, "delayed edit", "remote.test", delayedEditAt)),
            CancellationToken.None);

        response.Applied.Should().BeTrue();
        var updated = await _h.MessagesStorage.GetByFederatedIdAsync(chat.Id, federatedId);
        updated!.Content!.Text.Should().Be("delayed edit");
        updated.LastChangeAt.Should().Be(delayedEditAt);
        updated.ReadBy.Should().Contain(1);
    }

    [Fact]
    public async Task Handle_StaleEdit_IgnoredWithoutError()
    {
        var remoteUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), remoteUuid, "remote.test");
        var federatedId = Guid.NewGuid();
        var currentTs = DateTime.UtcNow;
        await _h.SeedFederatedMessage(chat.Id, federatedId, senderUuid: remoteUuid, text: "current", lastChangeAt: currentTs);
        var handler = CreateHandler();

        var response = await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, federatedId, "stale", "remote.test", currentTs.AddMinutes(-5))),
            CancellationToken.None);

        response.Applied.Should().BeFalse();
        var updated = await _h.MessagesStorage.GetByFederatedIdAsync(chat.Id, federatedId);
        updated!.Content!.Text.Should().Be("current");
    }

    [Fact]
    public async Task Handle_EditOnDeletedMessage_TerminallyIgnored()
    {
        var remoteUuid = Guid.NewGuid();
        var chat = await _h.SeedFederatedChat(1, Guid.NewGuid(), remoteUuid, "remote.test");
        var federatedId = Guid.NewGuid();
        await _h.SeedFederatedMessage(chat.Id, federatedId, senderUuid: remoteUuid, text: "deleted-content",
            lastChangeAt: DateTime.UtcNow.AddMinutes(-10), isDeleted: true);
        var handler = CreateHandler();

        // Метка правки новее удаления — но удаление терминально, правка всё равно игнорируется.
        var response = await handler.Handle(new ApplyFederatedEditCommand(
            BuildRequest(chat.Id, federatedId, "resurrected", "remote.test", DateTime.UtcNow)),
            CancellationToken.None);

        response.Applied.Should().BeFalse();
        var updated = await _h.MessagesStorage.GetByFederatedIdAsync(chat.Id, federatedId);
        updated!.IsDeleted.Should().BeTrue();
        updated.Content!.Text.Should().Be("deleted-content");
    }
}
