namespace BarkFluff.Updates.Features.Shared;

using System.Threading;

public static class StreamBroadcast
{
    public static Task<bool[]> SendAsync<TTarget, TEvent>(
        IEnumerable<TTarget> targets,
        Func<TTarget, StreamSubscription<TEvent>> getSubscription,
        Func<TTarget, Task> send,
        Action<TTarget>? onSuccess,
        Action<TTarget, Exception>? onFailure,
        CancellationToken cancellationToken)
        where TEvent : class
    {
        return Task.WhenAll(targets.Select(target => SendToTargetAsync(
            target,
            getSubscription(target),
            send,
            onSuccess,
            onFailure,
            cancellationToken)));
    }

    private static async Task<bool> SendToTargetAsync<TTarget, TEvent>(
        TTarget target,
        StreamSubscription<TEvent> subscription,
        Func<TTarget, Task> send,
        Action<TTarget>? onSuccess,
        Action<TTarget, Exception>? onFailure,
        CancellationToken cancellationToken)
        where TEvent : class
    {
        try
        {
            await send(target);
            onSuccess?.Invoke(target);
            return true;
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException) when (subscription.IsClosed)
        {
            return false;
        }
        catch (Exception exception)
        {
            onFailure?.Invoke(target, exception);
            return false;
        }
    }
}
