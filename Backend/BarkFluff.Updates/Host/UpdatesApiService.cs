namespace BarkFluff.Updates.Host;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Updates.Features.Shared;
using BarkFluff.Updates.Features.SubscribeNewMessages;

using Grpc.Core;

using GrpcServer.XAuth;

using Microsoft.AspNetCore.Authorization;
using Microsoft.Extensions.Logging;

using Proto.Updates;

using Shared.Identity;

using System.Threading;
using System.Threading.Tasks;

[Authorize(Policy = nameof(TokenType.User))]
public class UpdatesApiService : BarkFluff.Proto.Updates.UpdatesApi.UpdatesApiBase
{
    private static readonly TimeSpan NewMessagesHeartbeatInterval = TimeSpan.FromSeconds(15);

    private readonly UserContext _userContext;
    private readonly StreamSubscriptionsManager _newMessagesSubscriptionsManager;
    private readonly Features.SubscribeMessagesRead.StreamSubscriptionsManager _newReadBySubscriptionsManager;
    private readonly Features.SubscribeMessagesEdited.StreamSubscriptionsManager _editedSubscriptionsManager;
    private readonly Features.SubscribeMessagesDeleted.StreamSubscriptionsManager _deletedSubscriptionsManager;
    private readonly Features.SubscribeMessagesPinned.StreamSubscriptionsManager _pinnedSubscriptionsManager;
    private readonly Features.SubscribeMessagesUnpinned.StreamSubscriptionsManager _unpinnedSubscriptionsManager;
    private readonly Features.SubscribeAllMessagesUnpinned.StreamSubscriptionsManager _allUnpinnedSubscriptionsManager;
    private readonly Features.SubscribeChatHidden.StreamSubscriptionsManager _chatHiddenSubscriptionsManager;
    private readonly Features.SubscribeChatFoldersChanged.StreamSubscriptionsManager _chatFoldersChangedSubscriptionsManager;
    private readonly Features.SubscribeChatListStateChanged.StreamSubscriptionsManager _chatListStateChangedSubscriptionsManager;
    private readonly Features.SubscribePrivateMessages.StreamSubscriptionsManager _privateMessagesSubscriptionsManager;
    private readonly Features.SubscribePrivateMessageEdits.StreamSubscriptionsManager _privateMessageEditsSubscriptionsManager;
    private readonly Features.SubscribePrivateMessageDeletes.StreamSubscriptionsManager _privateMessageDeletesSubscriptionsManager;
    private readonly Features.SubscribePrivateMessagesRead.StreamSubscriptionsManager _privateMessagesReadSubscriptionsManager;
    private readonly Features.SubscribePrivateChatInvites.StreamSubscriptionsManager _privateChatInvitesSubscriptionsManager;
    private readonly Features.SubscribePrivateChatInviteResolutions.StreamSubscriptionsManager _privateChatInviteResolutionsSubscriptionsManager;
    private readonly Features.SubscribeSecretChatInvites.StreamSubscriptionsManager _secretChatInvitesSubscriptionsManager;
    private readonly Features.SubscribeSecretChatResolutions.StreamSubscriptionsManager _secretChatResolutionsSubscriptionsManager;
    private readonly Features.SubscribeSecretMessages.StreamSubscriptionsManager _secretMessagesSubscriptionsManager;
    private readonly MetricsCollector _metrics;
    private readonly ILogger<UpdatesApiService> _logger;
    private readonly TimeProvider _timeProvider;

    public UpdatesApiService(
        UserContext userContext,
        StreamSubscriptionsManager newMessagesSubscriptionsManager,
        Features.SubscribeMessagesRead.StreamSubscriptionsManager newReadBySubscriptionsManager,
        Features.SubscribeMessagesEdited.StreamSubscriptionsManager editedSubscriptionsManager,
        Features.SubscribeMessagesDeleted.StreamSubscriptionsManager deletedSubscriptionsManager,
        Features.SubscribeMessagesPinned.StreamSubscriptionsManager pinnedSubscriptionsManager,
        Features.SubscribeMessagesUnpinned.StreamSubscriptionsManager unpinnedSubscriptionsManager,
        Features.SubscribeAllMessagesUnpinned.StreamSubscriptionsManager allUnpinnedSubscriptionsManager,
        Features.SubscribeChatHidden.StreamSubscriptionsManager chatHiddenSubscriptionsManager,
        Features.SubscribeChatFoldersChanged.StreamSubscriptionsManager chatFoldersChangedSubscriptionsManager,
        Features.SubscribeChatListStateChanged.StreamSubscriptionsManager chatListStateChangedSubscriptionsManager,
        Features.SubscribePrivateMessages.StreamSubscriptionsManager privateMessagesSubscriptionsManager,
        Features.SubscribePrivateMessageEdits.StreamSubscriptionsManager privateMessageEditsSubscriptionsManager,
        Features.SubscribePrivateMessageDeletes.StreamSubscriptionsManager privateMessageDeletesSubscriptionsManager,
        Features.SubscribePrivateMessagesRead.StreamSubscriptionsManager privateMessagesReadSubscriptionsManager,
        Features.SubscribePrivateChatInvites.StreamSubscriptionsManager privateChatInvitesSubscriptionsManager,
        Features.SubscribePrivateChatInviteResolutions.StreamSubscriptionsManager privateChatInviteResolutionsSubscriptionsManager,
        Features.SubscribeSecretChatInvites.StreamSubscriptionsManager secretChatInvitesSubscriptionsManager,
        Features.SubscribeSecretChatResolutions.StreamSubscriptionsManager secretChatResolutionsSubscriptionsManager,
        Features.SubscribeSecretMessages.StreamSubscriptionsManager secretMessagesSubscriptionsManager,
        MetricsCollector metrics,
        ILogger<UpdatesApiService> logger,
        TimeProvider? timeProvider = null)
    {
        _userContext = userContext;
        _newMessagesSubscriptionsManager = newMessagesSubscriptionsManager;
        _newReadBySubscriptionsManager = newReadBySubscriptionsManager;
        _editedSubscriptionsManager = editedSubscriptionsManager;
        _deletedSubscriptionsManager = deletedSubscriptionsManager;
        _pinnedSubscriptionsManager = pinnedSubscriptionsManager;
        _unpinnedSubscriptionsManager = unpinnedSubscriptionsManager;
        _allUnpinnedSubscriptionsManager = allUnpinnedSubscriptionsManager;
        _chatHiddenSubscriptionsManager = chatHiddenSubscriptionsManager;
        _chatListStateChangedSubscriptionsManager = chatListStateChangedSubscriptionsManager;
        _chatFoldersChangedSubscriptionsManager = chatFoldersChangedSubscriptionsManager;
        _privateMessagesSubscriptionsManager = privateMessagesSubscriptionsManager;
        _privateMessageEditsSubscriptionsManager = privateMessageEditsSubscriptionsManager;
        _privateMessageDeletesSubscriptionsManager = privateMessageDeletesSubscriptionsManager;
        _privateMessagesReadSubscriptionsManager = privateMessagesReadSubscriptionsManager;
        _privateChatInvitesSubscriptionsManager = privateChatInvitesSubscriptionsManager;
        _privateChatInviteResolutionsSubscriptionsManager = privateChatInviteResolutionsSubscriptionsManager;
        _secretChatInvitesSubscriptionsManager = secretChatInvitesSubscriptionsManager;
        _secretChatResolutionsSubscriptionsManager = secretChatResolutionsSubscriptionsManager;
        _secretMessagesSubscriptionsManager = secretMessagesSubscriptionsManager;
        _metrics = metrics;
        _logger = logger;
        _timeProvider = timeProvider ?? TimeProvider.System;
    }

    private long TotalActive =>
        _newMessagesSubscriptionsManager.ActiveCount
        + _newReadBySubscriptionsManager.ActiveCount
        + _editedSubscriptionsManager.ActiveCount
        + _deletedSubscriptionsManager.ActiveCount
        + _pinnedSubscriptionsManager.ActiveCount
        + _unpinnedSubscriptionsManager.ActiveCount
        + _allUnpinnedSubscriptionsManager.ActiveCount
        + _chatHiddenSubscriptionsManager.ActiveCount
        + _chatFoldersChangedSubscriptionsManager.ActiveCount
        + _chatListStateChangedSubscriptionsManager.ActiveCount
        + _privateMessagesSubscriptionsManager.ActiveCount
        + _privateMessageEditsSubscriptionsManager.ActiveCount
        + _privateMessageDeletesSubscriptionsManager.ActiveCount
        + _privateMessagesReadSubscriptionsManager.ActiveCount
        + _privateChatInvitesSubscriptionsManager.ActiveCount
        + _privateChatInviteResolutionsSubscriptionsManager.ActiveCount
        + _secretChatInvitesSubscriptionsManager.ActiveCount
        + _secretChatResolutionsSubscriptionsManager.ActiveCount
        + _secretMessagesSubscriptionsManager.ActiveCount;

    private Guid RequireDeviceId()
    {
        if (string.IsNullOrEmpty(_userContext.DeviceId) || !Guid.TryParse(_userContext.DeviceId, out var deviceId))
            throw new RpcException(new Status(StatusCode.Unauthenticated, "Device ID is required for this stream"));

        return deviceId;
    }

    public override Task SubscribeNewMessages(
        SubscribeNewMessagesRequest request,
        IServerStreamWriter<NewMessageEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _newMessagesSubscriptionsManager,
            _userContext.UserId,
            responseStream,
            context,
            "new_messages_subscriptions_opened",
            "new_messages_subscriptions_closed",
            "new_messages_subscriptions_active",
            hasLegacyCounters: true,
            RunNewMessagesAsync);

    public override Task SubscribeMessagesRead(
        SubscribeMessagesReadRequest request,
        IServerStreamWriter<MessageReadEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _newReadBySubscriptionsManager, _userContext.UserId, responseStream, context,
            "read_by_subscriptions_opened", "read_by_subscriptions_closed", "read_by_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeMessagesEdited(
        SubscribeMessagesEditedRequest request,
        IServerStreamWriter<MessageEditedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _editedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "messages_edited_subscriptions_opened", "messages_edited_subscriptions_closed", "messages_edited_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeMessagesDeleted(
        SubscribeMessagesDeletedRequest request,
        IServerStreamWriter<MessageDeletedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _deletedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "messages_deleted_subscriptions_opened", "messages_deleted_subscriptions_closed", "messages_deleted_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeMessagesPinned(
        SubscribeMessagesPinnedRequest request,
        IServerStreamWriter<MessagePinnedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _pinnedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "messages_pinned_subscriptions_opened", "messages_pinned_subscriptions_closed", "messages_pinned_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeMessagesUnpinned(
        SubscribeMessagesUnpinnedRequest request,
        IServerStreamWriter<MessageUnpinnedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _unpinnedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "messages_unpinned_subscriptions_opened", "messages_unpinned_subscriptions_closed", "messages_unpinned_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeAllMessagesUnpinned(
        SubscribeAllMessagesUnpinnedRequest request,
        IServerStreamWriter<AllMessagesUnpinnedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _allUnpinnedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "all_messages_unpinned_subscriptions_opened", "all_messages_unpinned_subscriptions_closed", "all_messages_unpinned_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeChatHidden(
        SubscribeChatHiddenRequest request,
        IServerStreamWriter<ChatHiddenEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _chatHiddenSubscriptionsManager, _userContext.UserId, responseStream, context,
            "chats_hidden_subscriptions_opened", "chats_hidden_subscriptions_closed", "chats_hidden_subscriptions_active",
            hasLegacyCounters: true);

    public override Task SubscribeChatListStateChanged(
        SubscribeChatListStateChangedRequest request,
        IServerStreamWriter<ChatListStateChangedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _chatListStateChangedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "chat_list_state_changed_subscriptions_opened", "chat_list_state_changed_subscriptions_closed", "chat_list_state_changed_subscriptions_active");

    public override Task SubscribeChatFoldersChanged(
        SubscribeChatFoldersChangedRequest request,
        IServerStreamWriter<ChatFoldersChangedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _chatFoldersChangedSubscriptionsManager, _userContext.UserId, responseStream, context,
            "chat_folders_changed_subscriptions_opened", "chat_folders_changed_subscriptions_closed", "chat_folders_changed_subscriptions_active");

    public override Task SubscribePrivateMessages(
        SubscribePrivateMessagesRequest request,
        IServerStreamWriter<NewEncryptedMessageEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _privateMessagesSubscriptionsManager, _userContext.UserId, responseStream, context,
            "private_messages_subscriptions_opened", "private_messages_subscriptions_closed", "private_messages_subscriptions_active");

    public override Task SubscribePrivateMessageEdits(
        SubscribePrivateMessageEditsRequest request,
        IServerStreamWriter<EncryptedMessageEditedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _privateMessageEditsSubscriptionsManager, _userContext.UserId, responseStream, context,
            "private_message_edits_subscriptions_opened", "private_message_edits_subscriptions_closed", "private_message_edits_subscriptions_active");

    public override Task SubscribePrivateMessageDeletes(
        SubscribePrivateMessageDeletesRequest request,
        IServerStreamWriter<EncryptedMessageDeletedEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _privateMessageDeletesSubscriptionsManager, _userContext.UserId, responseStream, context,
            "private_message_deletes_subscriptions_opened", "private_message_deletes_subscriptions_closed", "private_message_deletes_subscriptions_active");

    public override Task SubscribePrivateMessagesRead(
        SubscribePrivateMessagesReadRequest request,
        IServerStreamWriter<PrivateMessagesReadEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _privateMessagesReadSubscriptionsManager, _userContext.UserId, responseStream, context,
            "private_messages_read_subscriptions_opened", "private_messages_read_subscriptions_closed", "private_messages_read_subscriptions_active");

    public override Task SubscribePrivateChatInvites(
        SubscribePrivateChatInvitesRequest request,
        IServerStreamWriter<PrivateChatInviteEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _privateChatInvitesSubscriptionsManager, _userContext.UserId, responseStream, context,
            "private_chat_invites_subscriptions_opened", "private_chat_invites_subscriptions_closed", "private_chat_invites_subscriptions_active");

    public override Task SubscribePrivateChatInviteResolutions(
        SubscribePrivateChatInviteResolutionsRequest request,
        IServerStreamWriter<PrivateChatInviteResolutionEvent> responseStream,
        ServerCallContext context)
        => RunUserSubscriptionAsync(
            _privateChatInviteResolutionsSubscriptionsManager, _userContext.UserId, responseStream, context,
            "private_chat_invite_resolutions_subscriptions_opened", "private_chat_invite_resolutions_subscriptions_closed", "private_chat_invite_resolutions_subscriptions_active");

    public override Task SubscribeSecretChatInvites(
        SubscribeSecretChatInvitesRequest request,
        IServerStreamWriter<SecretChatInviteEvent> responseStream,
        ServerCallContext context)
    {
        var userId = _userContext.UserId;
        var deviceId = RequireDeviceId();
        return RunDeviceSubscriptionAsync(
            _secretChatInvitesSubscriptionsManager, userId, deviceId, responseStream, context,
            "secret_chat_invites_subscriptions_opened", "secret_chat_invites_subscriptions_closed", "secret_chat_invites_subscriptions_active");
    }

    public override Task SubscribeSecretChatResolutions(
        SubscribeSecretChatResolutionsRequest request,
        IServerStreamWriter<SecretChatInviteResolutionEvent> responseStream,
        ServerCallContext context)
    {
        var userId = _userContext.UserId;
        var deviceId = RequireDeviceId();
        return RunDeviceSubscriptionAsync(
            _secretChatResolutionsSubscriptionsManager, userId, deviceId, responseStream, context,
            "secret_chat_resolutions_subscriptions_opened", "secret_chat_resolutions_subscriptions_closed", "secret_chat_resolutions_subscriptions_active");
    }

    public override Task SubscribeSecretMessages(
        SubscribeSecretMessagesRequest request,
        IServerStreamWriter<NewSecretMessageEvent> responseStream,
        ServerCallContext context)
    {
        var userId = _userContext.UserId;
        var deviceId = RequireDeviceId();
        return RunDeviceSubscriptionAsync(
            _secretMessagesSubscriptionsManager, userId, deviceId, responseStream, context,
            "secret_messages_subscriptions_opened", "secret_messages_subscriptions_closed", "secret_messages_subscriptions_active");
    }

    private async Task RunUserSubscriptionAsync<TEvent>(
        UserStreamSubscriptionsBase<TEvent> subscriptionsManager,
        long userId,
        IServerStreamWriter<TEvent> responseStream,
        ServerCallContext context,
        string openedMetric,
        string closedMetric,
        string activeMetric,
        bool hasLegacyCounters = false,
        Func<StreamSubscription<TEvent>, ServerCallContext, Task>? run = null)
        where TEvent : class
    {
        var subscriptionId = subscriptionsManager.RegisterSubscription(userId, responseStream);
        var subscription = subscriptionsManager.GetSubscription(userId, subscriptionId);
        RecordSubscriptionOpened(openedMetric, activeMetric, subscriptionsManager.ActiveCount, hasLegacyCounters);

        try
        {
            if (run is null)
                await subscription.WaitForCloseAsync(context.CancellationToken);
            else
                await run(subscription, context);
        }
        catch (OperationCanceledException) when (context.CancellationToken.IsCancellationRequested || subscription.IsClosed)
        {
        }
        catch (Exception exception)
        {
            _logger.LogWarning(exception, "Updates stream {StreamMetric} for user {UserId} ended with an error",
                openedMetric, userId);
            throw;
        }
        finally
        {
            subscriptionsManager.RemoveSubscription(userId, subscriptionId);
            await subscription.WaitForWriteCompletionAsync();
            RecordSubscriptionClosed(closedMetric, activeMetric, subscriptionsManager.ActiveCount, hasLegacyCounters);
        }
    }

    private async Task RunDeviceSubscriptionAsync<TEvent>(
        DeviceStreamSubscriptionsBase<TEvent> subscriptionsManager,
        long userId,
        Guid deviceId,
        IServerStreamWriter<TEvent> responseStream,
        ServerCallContext context,
        string openedMetric,
        string closedMetric,
        string activeMetric)
        where TEvent : class
    {
        var subscriptionId = subscriptionsManager.RegisterSubscription(userId, deviceId, responseStream);
        var subscription = subscriptionsManager.GetSubscription(userId, deviceId, subscriptionId);
        RecordSubscriptionOpened(openedMetric, activeMetric, subscriptionsManager.ActiveCount);

        try
        {
            await subscription.WaitForCloseAsync(context.CancellationToken);
        }
        catch (OperationCanceledException) when (context.CancellationToken.IsCancellationRequested || subscription.IsClosed)
        {
        }
        finally
        {
            subscriptionsManager.RemoveSubscription(userId, deviceId, subscriptionId);
            await subscription.WaitForWriteCompletionAsync();
            RecordSubscriptionClosed(closedMetric, activeMetric, subscriptionsManager.ActiveCount);
        }
    }

    private void RecordSubscriptionOpened(string openedMetric, string activeMetric, long activeCount, bool hasLegacyCounters = false)
    {
        _metrics.Increment(openedMetric);
        if (hasLegacyCounters)
            _metrics.Increment("active_subscriptions");
        _metrics.Set(activeMetric, activeCount);
        _metrics.Set("subscriptions_active_total", TotalActive);
    }

    private void RecordSubscriptionClosed(string closedMetric, string activeMetric, long activeCount, bool hasLegacyCounters = false)
    {
        _metrics.Increment(closedMetric);
        if (hasLegacyCounters)
            _metrics.Increment("active_subscriptions_removed");
        _metrics.Set(activeMetric, activeCount);
        _metrics.Set("subscriptions_active_total", TotalActive);
    }

    private async Task RunNewMessagesAsync(
        StreamSubscription<NewMessageEvent> subscription,
        ServerCallContext context)
    {
        using var subscriptionCancellation = CancellationTokenSource.CreateLinkedTokenSource(
            context.CancellationToken,
            subscription.ClosedToken);
        var cancellationToken = subscriptionCancellation.Token;

        // The empty first event confirms that the server stream was opened.
        // Heartbeats prevent idle proxies from closing the stream.
        await subscription.WriteAsync(new NewMessageEvent(), cancellationToken);

        using var heartbeat = new PeriodicTimer(NewMessagesHeartbeatInterval, _timeProvider);
        while (await heartbeat.WaitForNextTickAsync(cancellationToken))
            await subscription.WriteAsync(new NewMessageEvent(), cancellationToken);
    }
}
