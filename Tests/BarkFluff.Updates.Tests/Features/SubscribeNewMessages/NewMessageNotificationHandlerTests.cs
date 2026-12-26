using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Shared;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.SubscribeNewMessages;
using BarkFluff.Updates.Features.SubscribeNewMessages.Handlers;

using Google.Protobuf;
using Grpc.Core;

using Microsoft.Extensions.Logging.Abstractions;

namespace BarkFluff.Updates.Tests.Features.SubscribeNewMessages;

public class NewMessageNotificationHandlerTests
{
    [Fact]
    public async Task Handle_BroadcastsVoiceWaveformFromSerializedMessage()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var stream = new BlockingStream();
        stream.ReleaseFirstWrite();
        subscriptions.RegisterSubscription(1, stream);
        var handler = new NewMessageNotificationHandler(
            subscriptions, NullLogger<NewMessageNotificationHandler>.Instance, new MetricsCollector());
        var wave = ByteString.CopyFrom(new byte[63]);
        var message = new Message { Content = new MessageContent() };
        message.Content.Attachments.Add(new MessageAttachment { Type = MessageAttachmentType.Voice, VoiceWaveform = wave });

        await handler.Handle(new NewMessageNotification(Message.Parser.ParseFrom(message.ToByteArray()), [1], Guid.NewGuid()), default);

        stream.Writes.Single().Message.Content.Attachments.Single().VoiceWaveform.ToByteArray().Should().Equal(wave.ToByteArray());
    }

    [Fact]
    public async Task Handle_SerializesWritesToTheSameUserStream()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var stream = new BlockingStream();
        subscriptions.RegisterSubscription(1, stream);
        var handler = new NewMessageNotificationHandler(
            subscriptions,
            NullLogger<NewMessageNotificationHandler>.Instance,
            new MetricsCollector());

        var first = handler.Handle(Notification(1), CancellationToken.None);
        await stream.FirstWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));

        var second = handler.Handle(Notification(2), CancellationToken.None);
        var concurrentWriteStarted = false;
        try
        {
            await stream.ConcurrentWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));
            concurrentWriteStarted = true;
        }
        catch (TimeoutException)
        {
            // The second write remains behind the first write's per-subscription gate.
        }

        stream.ReleaseFirstWrite();
        await Task.WhenAll(first, second);

        concurrentWriteStarted.Should().BeFalse();
        stream.ConcurrentWriteDetected.Should().BeFalse();
        stream.Writes.Should().HaveCount(2);
    }

    [Fact]
    public async Task Handle_RecordsDelayFromLocalOriginAfterStreamWrite()
    {
        var subscriptions = new StreamSubscriptionsManager();
        var stream = new BlockingStream();
        subscriptions.RegisterSubscription(1, stream);
        var metrics = new MetricsCollector();
        var handler = new NewMessageNotificationHandler(
            subscriptions, NullLogger<NewMessageNotificationHandler>.Instance, metrics);

        var pendingWrite = handler.Handle(
            Notification(1) with { LocalOriginAt = DateTimeOffset.UtcNow.AddSeconds(-1) },
            CancellationToken.None);
        await stream.FirstWriteStarted.Task.WaitAsync(TimeSpan.FromSeconds(1));
        metrics.SnapshotAndReset().Should().NotContainKey("updates_new_message_origin_to_stream_write_ms_p50");

        stream.ReleaseFirstWrite();
        await pendingWrite;
        metrics.SnapshotAndReset().Should().ContainKey("updates_new_message_origin_to_stream_write_ms_p50");
    }

    private static NewMessageNotification Notification(long messageId)
        => new(new Message { Id = messageId }, [1], Guid.NewGuid());

    private sealed class BlockingStream : IServerStreamWriter<NewMessageEvent>
    {
        private readonly TaskCompletionSource _releaseFirstWrite =
            new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _activeWrites;
        private int _writeCount;

        public TaskCompletionSource FirstWriteStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource ConcurrentWriteStarted { get; } =
            new(TaskCreationOptions.RunContinuationsAsynchronously);

        public List<NewMessageEvent> Writes { get; } = [];

        public bool ConcurrentWriteDetected { get; private set; }

        public WriteOptions? WriteOptions { get; set; }

        public async Task WriteAsync(NewMessageEvent message)
        {
            var activeWrites = Interlocked.Increment(ref _activeWrites);
            if (activeWrites > 1)
            {
                ConcurrentWriteDetected = true;
                ConcurrentWriteStarted.TrySetResult();
            }

            var writeNumber = Interlocked.Increment(ref _writeCount);
            if (writeNumber == 1)
            {
                FirstWriteStarted.TrySetResult();
                await _releaseFirstWrite.Task;
            }

            Writes.Add(message);
            Interlocked.Decrement(ref _activeWrites);
        }

        public Task WriteAsync(NewMessageEvent message, CancellationToken cancellationToken)
            => WriteAsync(message);

        public void ReleaseFirstWrite() => _releaseFirstWrite.TrySetResult();
    }
}
