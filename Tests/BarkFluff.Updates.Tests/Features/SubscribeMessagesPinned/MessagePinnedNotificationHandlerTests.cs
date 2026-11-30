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
        var handler = new MessagePinnedNotificationHandler(
            subscriptions,
            NullLogger<MessagePinnedNotificationHandler>.Instance,
            new MetricsCollector());

        var first = handler.Handle(Notification(1), CancellationToken.None);
        await stream.FirstWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        var second = handler.Handle(Notification(2), CancellationToken.None);
        var overlapped = false;
        try
        {
            await stream.ConcurrentWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));
            overlapped = true;
        }
        catch (TimeoutException)
        {
            // A serialized writer cannot enter the controlled writer until the first write is released.
        }

        stream.ReleaseFirstWrite();
        await Task.WhenAll(first, second);

        overlapped.Should().BeFalse();
        stream.MaximumConcurrentWrites.Should().Be(1);
        stream.Writes.Select(message => message.MessageId).Should().BeEquivalentTo([1L, 2L]);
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

        public TaskCompletionSource ConcurrentWriteStarted { get; } =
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
            else if (activeWrites > 1)
            {
                ConcurrentWriteStarted.TrySetResult();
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
