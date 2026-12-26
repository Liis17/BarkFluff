using System.Security.Claims;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.ReliableChatPush;
using BarkFluff.Messages.Host;
using BarkFluff.Messages.Persistence;
using BarkFluff.Messages.Tests.Host;
using BarkFluff.Proto.Messages;
using Grpc.Core;
using MediatR;
using Microsoft.AspNetCore.Http;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;

namespace BarkFluff.Messages.Tests.Features;

public class NotificationSnapshotTests
{
    [Theory]
    [InlineData("CloudMessaging", true)]
    [InlineData("Messages", false)]
    [InlineData(null, false)]
    public async Task ServiceClaim_OnlyCloudMessagingCanReadSnapshot(string? service, bool allowed)
    {
        var mediator = new Mock<IMediator>();
        var context = new TestServerCallContext();
        var identity = new ClaimsIdentity("test");
        identity.AddClaim(new Claim("x-token-type", "Service"));
        identity.AddClaim(new Claim("service-name", "MessagesServiceClient"));
        if (service != null) identity.AddClaim(new Claim("x-service-id", service));
        context.UserState["__HttpContext"] = new DefaultHttpContext { User = new ClaimsPrincipal(identity) };
        var rpc = new MessagesServerApiService(mediator.Object);
        var request = new GetNotificationSnapshotRequest
        {
            ChatId = Guid.NewGuid().ToString(), MessageId = 42, UserIds = { 1 }
        };
        if (!allowed)
        {
            var act = async () => await rpc.GetNotificationSnapshot(request, context);
            (await act.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.PermissionDenied);
            mediator.VerifyNoOtherCalls();
            return;
        }
        await rpc.GetNotificationSnapshot(request, context);
        mediator.Verify(m => m.Send(It.IsAny<GetNotificationSnapshotQuery>(), It.IsAny<CancellationToken>()), Times.Once);
        request.UserIds.Add(Enumerable.Range(2, 500).Select(i => (long)i));
        var invalid = async () => await rpc.GetNotificationSnapshot(request, context);
        (await invalid.Should().ThrowAsync<RpcException>()).Which.StatusCode.Should().Be(StatusCode.InvalidArgument);
    }

    [Fact]
    public async Task Snapshot_ProjectsCurrentVersionAndOneImage_FiltersAudienceAndTombstones()
    {
        await using var connection = new SqliteConnection("Data Source=:memory:");
        await connection.OpenAsync();
        var helper = new TestHelper(new DbContextOptionsBuilder<MessagesContext>().UseSqlite(connection).Options);
        await using var db = helper.DbContext;
        await db.Database.EnsureCreatedAsync();
        var chat = await helper.SeedChat(memberUserIds: [1, 2, 3, 4, 5]);
        var message = await helper.SeedMessage(chat.Id, 1, readBy: [1, 3]);
        chat.Members!.Single(m => m.UserId == 4).HiddenAt = message.SentAt;
        chat.Members!.Single(m => m.UserId == 5).HiddenAt = message.SentAt.AddSeconds(-1);
        message.Content!.Text = new string('x', 255) + "🐾more";
        message.EditedAt = DateTime.UtcNow;
        message.IsEdited = true;
        message.Content.Attachments =
        [
            new() { Type = MessageAttachmentType.Document, FileId = "doc" },
            new() { Type = MessageAttachmentType.Image, FileId = "img", PreviewFileId = "prev",
                FileSize = 987654, OriginServer = "peer.test", PreviewUrl = new string('u', 4096) }
        ];
        await db.SaveChangesAsync();
        var handler = new GetNotificationSnapshotHandler(db);
        var query = new GetNotificationSnapshotQuery(chat.Id, message.Id, [1, 2, 3, 4, 5, 6, 2]);
        var result = await handler.Handle(query, default);
        result.EligibleUserIds.Should().Equal(2, 5);
        result.AttachmentCount.Should().Be(2);
        result.Message.HistoryRevision.Should().Be(message.HistoryRevision);
        result.Message.ReadBy.Should().BeEmpty();
        result.Message.Content.Text.Should().Be(new string('x', 255));
        result.Message.Content.Attachments.Should().ContainSingle().Which.Should().BeEquivalentTo(new
        {
            FileId = "img", PreviewFileId = "prev", OriginServer = "peer.test", AttachmentSize = 987654L, PreviewUrl = ""
        });
        (await handler.Handle(query with { UserIds = [3, 4] }, default)).Message.Should().BeNull();
        message.Content.Attachments[1].OriginServer = new string('s', 256);
        await db.SaveChangesAsync();
        var invalid = await handler.Handle(query, default);
        invalid.Message.Content.Attachments.Single().FileId.Should().BeEmpty();
        invalid.Message.Content.Attachments.Single().PreviewFileId.Should().BeEmpty();
        message.IsDeleted = true;
        await db.SaveChangesAsync();
        (await handler.Handle(query, default)).Message.Should().BeNull();
    }

    [Fact]
    public async Task SystemEvent_KeepsExplicitRecipientAfterKick()
    {
        var helper = new TestHelper();
        var chat = await helper.SeedChat(isGroupChat: true, memberUserIds: [1, 2]);
        var message = await helper.SeedMessage(chat.Id, 1, type: MessageContentType.System);
        var result = await new GetNotificationSnapshotHandler(helper.DbContext).Handle(
            new GetNotificationSnapshotQuery(chat.Id, message.Id, [1, 3]), default);
        result.EligibleUserIds.Should().Equal(3);
    }
}
