using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Proto.Shared;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeNewMessages;
using BarkFluff.Updates.Features.SubscribeNewMessages.Handlers;
using BarkFluff.Updates.Features.SubscribeMessagesPinned.Handlers;
using BarkFluff.Updates.Host;
using BarkFluff.Shared.Identity;

using Grpc.Core;

using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.Logging.Abstractions;

using System.Security.Claims;

namespace BarkFluff.Updates.Tests.Host;

public class UpdatesApiServiceTests
{
    [Fact]
    public async Task SubscribeNewMessages_SerializesInitialEventNotificationsAndHeartbeat()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var metrics = new MetricsCollector();
        var timeProvider = new ManualTimeProvider();
        var service = CreateService(subscriptions, metrics, timeProvider);
        var stream = new ControlledStream();
        using var rpcCancellation = new CancellationTokenSource();
        var callContext = new TestServerCallContext(rpcCancellation.Token);

        var subscriptionTask = service.SubscribeNewMessages(new SubscribeNewMessagesRequest(), stream, callContext);
        await stream.FirstWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        var notificationHandler = new NewMessageNotificationHandler(
            subscriptions,
            NullLogger<NewMessageNotificationHandler>.Instance,
            metrics);
        var notificationTask = notificationHandler.Handle(
            new NewMessageNotification(new Message { Id = 17 }, [42], Guid.NewGuid()),
            CancellationToken.None);
        notificationTask.IsCompleted.Should().BeFalse();

        stream.ReleaseFirstWrite();
        await notificationTask;
        await timeProvider.TimerCreated.Task.WaitAsync(TimeSpan.FromSeconds(1));
        timeProvider.Advance(TimeSpan.FromSeconds(15));
        await stream.ThirdWriteCompleted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        stream.MaximumConcurrentWrites.Should().Be(1);
        stream.Writes.Should().HaveCount(3);
        stream.Writes[0].Message.Should().BeNull();
        stream.Writes[0].ChatId.Should().BeEmpty();
        stream.Writes[1].Message.Id.Should().Be(17);
        stream.Writes[2].Message.Should().BeNull();

        rpcCancellation.Cancel();
        await subscriptionTask;
        subscriptions.ActiveCount.Should().Be(0);
    }

    [Fact]
    public async Task SubscribeNewMessages_RpcCancellationAbortsActiveWriteAndRemovesSubscription()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var service = CreateService(subscriptions, new MetricsCollector(), new ManualTimeProvider());
        var stream = new ControlledStream();
        using var rpcCancellation = new CancellationTokenSource();
        var callContext = new TestServerCallContext(rpcCancellation.Token);

        var subscriptionTask = service.SubscribeNewMessages(new SubscribeNewMessagesRequest(), stream, callContext);
        await stream.FirstWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        rpcCancellation.Cancel();

        await subscriptionTask;
        await stream.FirstWriteCanceled.Task.WaitAsync(TimeSpan.FromSeconds(1));
        subscriptions.ActiveCount.Should().Be(0);
        stream.Writes.Should().BeEmpty();
    }

    [Fact]
    public async Task SubscribeNewMessages_InitialWriteFailureReachesTheCaller()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var service = CreateService(subscriptions, new MetricsCollector(), new ManualTimeProvider());
        var stream = new Mock<IServerStreamWriter<NewMessageEvent>>();
        stream.Setup(writer => writer.WriteAsync(It.IsAny<NewMessageEvent>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new InvalidOperationException("Initial write failed"));
        var callContext = new TestServerCallContext(CancellationToken.None);

        Func<Task> subscribe = () => service.SubscribeNewMessages(
            new SubscribeNewMessagesRequest(), stream.Object, callContext);

        await subscribe.Should().ThrowAsync<InvalidOperationException>().WithMessage("Initial write failed");
        subscriptions.ActiveCount.Should().Be(0);
    }

    [Fact]
    public async Task RpcCancellation_WaitsForPendingNotificationWriteToFinish()
    {
        var pinnedSubscriptions = new global::BarkFluff.Updates.Features.SubscribeMessagesPinned.StreamSubscriptionsManager();
        var service = CreateService(
            new StreamSubscriptionsManager(),
            new MetricsCollector(),
            new ManualTimeProvider(),
            pinnedSubscriptions);
        var stream = new ControlledPinnedStream();
        using var rpcCancellation = new CancellationTokenSource();
        var callContext = new TestServerCallContext(rpcCancellation.Token);
        var subscriptionTask = service.SubscribeMessagesPinned(
            new SubscribeMessagesPinnedRequest(), stream, callContext);

        var notificationHandler = new MessagePinnedNotificationHandler(
            pinnedSubscriptions,
            NullLogger<MessagePinnedNotificationHandler>.Instance,
            new MetricsCollector());
        var notificationTask = notificationHandler.Handle(
            new global::BarkFluff.Updates.Features.SubscribeMessagesPinned.MessagePinnedNotification(
                Guid.NewGuid(), 17, 42, DateTime.UtcNow, [42]),
            CancellationToken.None);
        await stream.WriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        rpcCancellation.Cancel();
        await stream.WriteCancellationStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        // The RPC stays alive until the underlying writer has finished aborting.
        subscriptionTask.IsCompleted.Should().BeFalse();
        stream.FinishCanceledWrite();
        await subscriptionTask;
        await notificationTask;
        pinnedSubscriptions.ActiveCount.Should().Be(0);
    }

    private static UpdatesApiService CreateService(
        StreamSubscriptionsManager newMessagesSubscriptionsManager,
        MetricsCollector metrics,
        TimeProvider timeProvider,
        global::BarkFluff.Updates.Features.SubscribeMessagesPinned.StreamSubscriptionsManager? pinnedSubscriptionsManager = null)
    {
        var httpContext = new DefaultHttpContext
        {
            User = new ClaimsPrincipal(new ClaimsIdentity(
            [
                new Claim(IdentityClaims.UserId, "42"),
                new Claim(IdentityClaims.TokenType, TokenType.User.ToString())
            ], "test"))
        };
        var userContext = new UserContext(new HttpContextAccessor { HttpContext = httpContext });

        return new UpdatesApiService(
            userContext,
            newMessagesSubscriptionsManager,
            new global::BarkFluff.Updates.Features.SubscribeMessagesRead.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeMessagesEdited.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeMessagesDeleted.StreamSubscriptionsManager(),
            pinnedSubscriptionsManager ?? new global::BarkFluff.Updates.Features.SubscribeMessagesPinned.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeMessagesUnpinned.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeAllMessagesUnpinned.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeChatHidden.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeChatFoldersChanged.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeChatListStateChanged.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribePrivateMessages.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribePrivateMessageEdits.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribePrivateMessageDeletes.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribePrivateMessagesRead.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribePrivateChatInvites.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribePrivateChatInviteResolutions.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeSecretChatInvites.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeSecretChatResolutions.StreamSubscriptionsManager(),
            new global::BarkFluff.Updates.Features.SubscribeSecretMessages.StreamSubscriptionsManager(),
            metrics,
            NullLogger<UpdatesApiService>.Instance,
            timeProvider);
    }

    private sealed class ControlledStream : IServerStreamWriter<NewMessageEvent>
    {
        private readonly TaskCompletionSource _releaseFirstWrite =
            new(TaskCreationOptions.RunContinuationsAsynchronously);
        private readonly object _writesSync = new();
        private int _activeWrites;
        private int _maximumConcurrentWrites;
        private int _writeCount;

        public TaskCompletionSource FirstWriteStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource ThirdWriteCompleted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource FirstWriteCanceled { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public List<NewMessageEvent> Writes { get; } = [];

        public int MaximumConcurrentWrites => Volatile.Read(ref _maximumConcurrentWrites);

        public WriteOptions? WriteOptions { get; set; }

        public Task WriteAsync(NewMessageEvent message)
            => WriteAsync(message, CancellationToken.None);

        public async Task WriteAsync(NewMessageEvent message, CancellationToken cancellationToken)
        {
            var activeWrites = Interlocked.Increment(ref _activeWrites);
            UpdateMaximumConcurrentWrites(activeWrites);
            var writeNumber = Interlocked.Increment(ref _writeCount);
            try
            {
                if (writeNumber == 1)
                {
                    FirstWriteStarted.TrySetResult();
                    await _releaseFirstWrite.Task.WaitAsync(cancellationToken);
                }

                lock (_writesSync)
                    Writes.Add(message);

                if (writeNumber == 3)
                    ThirdWriteCompleted.TrySetResult();
            }
            catch (OperationCanceledException) when (writeNumber == 1)
            {
                FirstWriteCanceled.TrySetResult();
                throw;
            }
            finally
            {
                Interlocked.Decrement(ref _activeWrites);
            }
        }

        public void ReleaseFirstWrite() => _releaseFirstWrite.TrySetResult();

        private void UpdateMaximumConcurrentWrites(int activeWrites)
        {
            int observed;
            do
            {
                observed = Volatile.Read(ref _maximumConcurrentWrites);
                if (activeWrites <= observed)
                    return;
            }
            while (Interlocked.CompareExchange(ref _maximumConcurrentWrites, activeWrites, observed) != observed);
        }
    }

    private sealed class ControlledPinnedStream : IServerStreamWriter<MessagePinnedEvent>
    {
        private readonly TaskCompletionSource _finishCanceledWrite =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource WriteStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource WriteCancellationStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public WriteOptions? WriteOptions { get; set; }

        public Task WriteAsync(MessagePinnedEvent message)
            => WriteAsync(message, CancellationToken.None);

        public async Task WriteAsync(MessagePinnedEvent message, CancellationToken cancellationToken)
        {
            WriteStarted.TrySetResult();
            try
            {
                await Task.Delay(Timeout.InfiniteTimeSpan, cancellationToken);
            }
            catch (OperationCanceledException)
            {
                WriteCancellationStarted.TrySetResult();
                await _finishCanceledWrite.Task;
                throw;
            }
        }

        public void FinishCanceledWrite() => _finishCanceledWrite.TrySetResult();
    }

    private sealed class ManualTimeProvider : TimeProvider
    {
        private readonly object _timersSync = new();
        private readonly List<ManualTimer> _timers = [];

        public TaskCompletionSource TimerCreated { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public override ITimer CreateTimer(TimerCallback callback, object? state, TimeSpan dueTime, TimeSpan period)
        {
            var timer = new ManualTimer(callback, state, dueTime, period);
            lock (_timersSync)
                _timers.Add(timer);
            TimerCreated.TrySetResult();
            return timer;
        }

        public void Advance(TimeSpan amount)
        {
            ManualTimer[] timers;
            lock (_timersSync)
                timers = _timers.ToArray();

            foreach (var timer in timers)
                timer.Advance(amount);
        }
    }

    private sealed class ManualTimer(
        TimerCallback callback,
        object? state,
        TimeSpan dueTime,
        TimeSpan period) : ITimer
    {
        private readonly object _sync = new();
        private TimeSpan _remaining = dueTime;
        private TimeSpan _period = period;
        private bool _disposed;

        public bool Change(TimeSpan newDueTime, TimeSpan newPeriod)
        {
            lock (_sync)
            {
                if (_disposed)
                    return false;

                _remaining = newDueTime;
                _period = newPeriod;
                return true;
            }
        }

        public void Dispose()
        {
            lock (_sync)
                _disposed = true;
        }

        public ValueTask DisposeAsync()
        {
            Dispose();
            return ValueTask.CompletedTask;
        }

        public void Advance(TimeSpan amount)
        {
            bool fire;
            lock (_sync)
            {
                if (_disposed || _remaining == Timeout.InfiniteTimeSpan)
                    return;

                if (amount < _remaining)
                {
                    _remaining -= amount;
                    return;
                }

                fire = true;
                _remaining = _period;
            }

            if (fire)
                callback(state);
        }
    }

    private sealed class TestServerCallContext(CancellationToken cancellationToken) : ServerCallContext
    {
        private Status _status;
        private WriteOptions? _writeOptions;

        protected override string MethodCore => "updates/SubscribeNewMessages";
        protected override string HostCore => "test";
        protected override string PeerCore => "test";
        protected override DateTime DeadlineCore => DateTime.MaxValue;
        protected override Metadata RequestHeadersCore => new();
        protected override CancellationToken CancellationTokenCore => cancellationToken;
        protected override Metadata ResponseTrailersCore => new();

        protected override Status StatusCore
        {
            get => _status;
            set => _status = value;
        }

        protected override WriteOptions? WriteOptionsCore
        {
            get => _writeOptions;
            set => _writeOptions = value;
        }

        protected override AuthContext AuthContextCore => null!;
        protected override IDictionary<object, object> UserStateCore { get; } = new Dictionary<object, object>();

        protected override Task WriteResponseHeadersAsyncCore(Metadata responseHeaders)
            => Task.CompletedTask;

        protected override ContextPropagationToken CreatePropagationTokenCore(ContextPropagationOptions? options)
            => throw new NotSupportedException();
    }
}
