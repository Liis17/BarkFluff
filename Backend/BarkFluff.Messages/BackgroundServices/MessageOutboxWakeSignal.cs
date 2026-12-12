using System.Threading.Channels;

namespace BarkFluff.Messages.BackgroundServices;

/// <summary>Coalesces committed outbox writes into a bounded dispatcher wake-up.</summary>
public sealed class MessageOutboxWakeSignal
{
    private readonly Channel<bool> _channel = Channel.CreateBounded<bool>(new BoundedChannelOptions(1)
    {
        SingleReader = true,
        SingleWriter = false,
        FullMode = BoundedChannelFullMode.DropWrite,
    });

    public void Wake() => _channel.Writer.TryWrite(true);

    public bool TryConsumeWake() => _channel.Reader.TryRead(out _);

    public async Task WaitForWakeOrTimeoutAsync(TimeSpan timeout, CancellationToken cancellationToken)
    {
        using var waitToken = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var wake = _channel.Reader.ReadAsync(waitToken.Token).AsTask();
        var delay = Task.Delay(timeout, waitToken.Token);
        await Task.WhenAny(wake, delay);
        waitToken.Cancel();

        try
        {
            await Task.WhenAll(wake, delay);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            // The competing wait was canceled after the wake or timeout won.
        }
    }
}
