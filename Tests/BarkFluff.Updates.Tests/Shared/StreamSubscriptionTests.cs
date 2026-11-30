using BarkFluff.Updates.Features.Shared;

using Grpc.Core;

namespace BarkFluff.Updates.Tests.Shared;

public class StreamSubscriptionTests
{
    [Fact]
    public async Task WriteAsync_TimeoutCancelsUnderlyingWriteAndClosesOnlyThisSubscription()
    {
        var blockedWriter = new ControlledStream(waitUntilCanceled: true, waitForCancellationRelease: true);
        var timedOutSubscription = new StreamSubscription<TestEvent>(blockedWriter, TimeSpan.FromMilliseconds(50));

        var writeTask = timedOutSubscription.WriteAsync(new TestEvent(), CancellationToken.None);
        await blockedWriter.WriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));
        await blockedWriter.WriteCanceled.Task.WaitAsync(TimeSpan.FromSeconds(1));
        writeTask.IsCompleted.Should().BeFalse();
        blockedWriter.FinishCancellation();

        Func<Task> write = () => writeTask;
        await write.Should().ThrowAsync<TimeoutException>();
        timedOutSubscription.IsClosed.Should().BeTrue();

        var healthyWriter = new ControlledStream(waitUntilCanceled: false);
        var healthySubscription = new StreamSubscription<TestEvent>(healthyWriter);
        await healthySubscription.WriteAsync(new TestEvent(), CancellationToken.None);

        healthyWriter.WriteCount.Should().Be(1);
        healthySubscription.IsClosed.Should().BeFalse();
    }

    [Fact]
    public async Task Close_CancelsActiveWriteAndQueuedWriterBeforeTheyReturn()
    {
        var writer = new ControlledStream(waitUntilCanceled: true, waitForCancellationRelease: true);
        var subscription = new StreamSubscription<TestEvent>(writer, TimeSpan.FromSeconds(2));

        var activeWrite = subscription.WriteAsync(new TestEvent(), CancellationToken.None);
        await writer.WriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));
        var queuedWrite = subscription.WriteAsync(new TestEvent(), CancellationToken.None);

        subscription.Close();
        await writer.WriteCanceled.Task.WaitAsync(TimeSpan.FromSeconds(1));
        var writesDrained = subscription.WaitForWriteCompletionAsync();
        writesDrained.IsCompleted.Should().BeFalse();

        Func<Task> queuedWriteAction = () => queuedWrite;
        await queuedWriteAction.Should().ThrowAsync<OperationCanceledException>();
        writesDrained.IsCompleted.Should().BeFalse();
        writer.FinishCancellation();

        Func<Task> activeWriteAction = () => activeWrite;
        await activeWriteAction.Should().ThrowAsync<OperationCanceledException>();
        await writesDrained;
        writer.WriteCount.Should().Be(1);
        subscription.IsClosed.Should().BeTrue();
    }

    [Fact]
    public async Task WritesToDifferentSubscriptionsRemainIndependent()
    {
        var blockedWriter = new ControlledStream(waitUntilCanceled: true);
        var blockedSubscription = new StreamSubscription<TestEvent>(blockedWriter, TimeSpan.FromSeconds(2));
        var independentWriter = new ControlledStream(waitUntilCanceled: false);
        var independentSubscription = new StreamSubscription<TestEvent>(independentWriter);

        var blockedWrite = blockedSubscription.WriteAsync(new TestEvent(), CancellationToken.None);
        await blockedWriter.WriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));
        await independentSubscription.WriteAsync(new TestEvent(), CancellationToken.None);

        independentWriter.WriteCount.Should().Be(1);
        blockedSubscription.Close();
        Func<Task> blockedWriteAction = () => blockedWrite;
        await blockedWriteAction.Should().ThrowAsync<OperationCanceledException>();
    }

    private sealed class ControlledStream(
        bool waitUntilCanceled,
        bool waitForCancellationRelease = false) : IServerStreamWriter<TestEvent>
    {
        private readonly TaskCompletionSource _finishCancellation =
            new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _writeCount;

        public TaskCompletionSource WriteStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource WriteCanceled { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public int WriteCount => Volatile.Read(ref _writeCount);

        public WriteOptions? WriteOptions { get; set; }

        public Task WriteAsync(TestEvent message)
            => throw new InvalidOperationException("The cancellation-aware overload is expected.");

        public async Task WriteAsync(TestEvent message, CancellationToken cancellationToken)
        {
            Interlocked.Increment(ref _writeCount);
            WriteStarted.TrySetResult();
            if (!waitUntilCanceled)
                return;

            try
            {
                await Task.Delay(Timeout.InfiniteTimeSpan, cancellationToken);
            }
            catch (OperationCanceledException)
            {
                WriteCanceled.TrySetResult();
                if (waitForCancellationRelease)
                    await _finishCancellation.Task;
                throw;
            }
        }

        public void FinishCancellation() => _finishCancellation.TrySetResult();
    }
}
