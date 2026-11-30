using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeMessagesPinned;
using BarkFluff.Updates.Features.SubscribeMessagesPinned.Handlers;

using Grpc.Core;

using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Updates.Tests.Features.SubscribeMessagesPinned;

public class MessagePinnedNotificationHandlerTests
{
    [Fact]
    public async Task Handle_ConcurrentNotifications_DoNotWriteToSameStreamConcurrently()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var stream = new ControlledStream();
        subscriptions.RegisterSubscription(1, stream);
        var independentWrite = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var independentStream = new Mock<IServerStreamWriter<MessagePinnedEvent>>();
        independentStream.Setup(writer => writer.WriteAsync(It.IsAny<MessagePinnedEvent>(), It.IsAny<CancellationToken>()))
            .Returns(() =>
            {
                independentWrite.TrySetResult();
                return Task.CompletedTask;
            });
        subscriptions.RegisterSubscription(2, independentStream.Object);
        var handler = new MessagePinnedNotificationHandler(
            subscriptions,
            NullLogger<MessagePinnedNotificationHandler>.Instance,
            new MetricsCollector());

        var first = handler.Handle(Notification(1), CancellationToken.None);
        await stream.FirstWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        var second = handler.Handle(Notification(2) with { Members = [1, 2] }, CancellationToken.None);
        try
        {
            // The second notification reaches the other stream after attempting delivery to the busy stream.
            await independentWrite.Task.WaitAsync(TimeSpan.FromSeconds(5));
            second.IsCompleted.Should().BeFalse();
            stream.MaximumConcurrentWrites.Should().Be(1);
        }
        finally
        {
            stream.ReleaseFirstWrite();
            await Task.WhenAll(first, second);
        }

        stream.MaximumConcurrentWrites.Should().Be(1);
        stream.Writes.Select(message => message.MessageId).Should().Equal(1L, 2L);
    }

    [Fact]
    public async Task Handle_UnexpectedWriterCancellationCountsAsBroadcastError()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var failedStream = new Mock<IServerStreamWriter<MessagePinnedEvent>>();
        failedStream.Setup(writer => writer.WriteAsync(It.IsAny<MessagePinnedEvent>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new OperationCanceledException("Writer canceled without a cancellation request"));
        var id = subscriptions.RegisterSubscription(1, failedStream.Object);
        var metrics = new MetricsCollector();
        var handler = new MessagePinnedNotificationHandler(
            subscriptions, NullLogger<MessagePinnedNotificationHandler>.Instance, metrics);

        await handler.Handle(Notification(1), CancellationToken.None);

        subscriptions.GetSubscription(1, id).IsClosed.Should().BeTrue();
        metrics.SnapshotAndReset().Should().Contain("messages_pinned_broadcast_errors", 1);
    }

    private static MessagePinnedNotification Notification(long messageId)
        => new(Guid.NewGuid(), messageId, 42, DateTime.UtcNow, [1]);

    private sealed class ControlledStream : IServerStreamWriter<MessagePinnedEvent>
    {
        private readonly TaskCompletionSource _releaseFirstWrite =
            new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _activeWrites;
        private int _maximumConcurrentWrites;
        private int _writeCount;

        public TaskCompletionSource FirstWriteStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public List<MessagePinnedEvent> Writes { get; } = [];

        public int MaximumConcurrentWrites => Volatile.Read(ref _maximumConcurrentWrites);

        public WriteOptions? WriteOptions { get; set; }

        public async Task WriteAsync(MessagePinnedEvent message)
        {
            var activeWrites = Interlocked.Increment(ref _activeWrites);
            UpdateMaximumConcurrentWrites(activeWrites);
            var writeNumber = Interlocked.Increment(ref _writeCount);
            if (writeNumber == 1)
            {
                FirstWriteStarted.TrySetResult();
                await _releaseFirstWrite.Task;
            }

            lock (Writes)
                Writes.Add(message);

            Interlocked.Decrement(ref _activeWrites);
        }

        public Task WriteAsync(MessagePinnedEvent message, CancellationToken cancellationToken)
            => WriteAsync(message);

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
}
