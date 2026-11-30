namespace BarkFluff.Updates.Features.Shared;

using Grpc.Core;

using System.Threading;

/// <summary>
/// Одна gRPC-подписка. Все записи в её writer выполняются последовательно.
/// </summary>
public sealed class StreamSubscription<TEvent>
    where TEvent : class
{
    public static readonly TimeSpan DefaultWriteTimeout = TimeSpan.FromSeconds(30);

    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly CancellationTokenSource _closedCancellation = new();
    private readonly TaskCompletionSource _closed = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly object _writeStateSync = new();
    private readonly TimeSpan _writeTimeout;
    private TaskCompletionSource _writesDrained = CompletedSource();
    private int _pendingWriteCalls;
    private int _isClosed;

    public StreamSubscription(IServerStreamWriter<TEvent> stream, TimeSpan? writeTimeout = null)
    {
        Stream = stream;
        _writeTimeout = writeTimeout ?? DefaultWriteTimeout;
    }

    public IServerStreamWriter<TEvent> Stream { get; }

    public bool IsClosed => Volatile.Read(ref _isClosed) != 0;

    public CancellationToken ClosedToken => _closedCancellation.Token;

    public Task WaitForCloseAsync(CancellationToken cancellationToken)
        => _closed.Task.WaitAsync(cancellationToken);

    public async Task WaitForWriteCompletionAsync()
    {
        Task writesDrained;
        lock (_writeStateSync)
            writesDrained = _pendingWriteCalls == 0 ? Task.CompletedTask : _writesDrained.Task;

        await writesDrained;
    }

    public void Close()
    {
        bool cancel;
        lock (_writeStateSync)
        {
            cancel = _isClosed == 0;
            if (cancel)
            {
                _isClosed = 1;
                _closed.TrySetResult();
            }
        }

        if (cancel)
            _closedCancellation.Cancel();
    }

    public async Task WriteAsync(TEvent message, CancellationToken cancellationToken)
    {
        if (!TryBeginWrite())
            throw new OperationCanceledException(ClosedToken);

        using var timeout = new CancellationTokenSource(_writeTimeout);
        using var linkedCancellation = CancellationTokenSource.CreateLinkedTokenSource(
            cancellationToken,
            ClosedToken,
            timeout.Token);

        bool lockAcquired = false;
        try
        {
            await _writeLock.WaitAsync(linkedCancellation.Token);
            lockAcquired = true;

            // gRPC .NET 2.84.0's ASP.NET Core writer honors this token and aborts
            // a write on cancellation. Await the underlying write before releasing
            // the semaphore so another write cannot overlap it.
            await Stream.WriteAsync(message, linkedCancellation.Token);
        }
        catch (OperationCanceledException ex) when (
            timeout.IsCancellationRequested
            && !cancellationToken.IsCancellationRequested
            && !_closedCancellation.IsCancellationRequested)
        {
            Close();
            throw new TimeoutException($"Writing to the gRPC stream exceeded {_writeTimeout}.", ex);
        }
        catch
        {
            if (!cancellationToken.IsCancellationRequested && !_closedCancellation.IsCancellationRequested)
                Close();

            throw;
        }
        finally
        {
            if (lockAcquired)
                _writeLock.Release();
            EndWrite();
        }
    }

    private bool TryBeginWrite()
    {
        lock (_writeStateSync)
        {
            if (_isClosed != 0)
                return false;

            if (_pendingWriteCalls++ == 0)
                _writesDrained = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);

            return true;
        }
    }

    private void EndWrite()
    {
        lock (_writeStateSync)
        {
            if (--_pendingWriteCalls == 0)
                _writesDrained.TrySetResult();
        }
    }

    private static TaskCompletionSource CompletedSource()
    {
        var source = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        source.SetResult();
        return source;
    }
}
