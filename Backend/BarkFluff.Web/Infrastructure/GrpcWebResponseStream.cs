using System.Text;

namespace BarkFluff.Web.Infrastructure;

/// <summary>
/// Потоковый враппер для конвертации gRPC → gRPC-Web(-Text).
///
/// Для grpc-web-text каждый Write кодируется как независимый base64-чанк
/// с padding'ом и сразу флашится. По спеке gRPC-Web тело может состоять из
/// конкатенации таких чанков ('=' в середине потока — законный разделитель),
/// декодер grpc-web JS обрабатывает каждую 4-символьную группу независимо.
/// Это критично для server-streaming: буферизация остатка до следующего Write
/// задерживала бы хвост фрейма до следующего события.
///
/// Для grpc-web (бинарный) данные проходят насквозь.
/// </summary>
sealed class GrpcWebResponseStream : Stream
{
    private readonly Stream _inner;
    private readonly bool _base64;

    public GrpcWebResponseStream(Stream inner, bool base64)
    {
        _inner = inner;
        _base64 = base64;
    }

    public override bool CanRead => false;
    public override bool CanSeek => false;
    public override bool CanWrite => true;
    public override long Length => throw new NotSupportedException();
    public override long Position
    {
        get => throw new NotSupportedException();
        set => throw new NotSupportedException();
    }

    public override void Flush() => _inner.Flush();
    public override Task FlushAsync(CancellationToken cancellationToken) => _inner.FlushAsync(cancellationToken);

    public override int Read(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();

    public override void Write(byte[] buffer, int offset, int count)
    {
        WriteAsync(buffer.AsMemory(offset, count)).AsTask().GetAwaiter().GetResult();
    }

    public override async Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken)
    {
        await WriteAsync(buffer.AsMemory(offset, count), cancellationToken);
    }

    public override async ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken cancellationToken = default)
    {
        if (buffer.Length == 0) return;

        if (!_base64)
        {
            await _inner.WriteAsync(buffer, cancellationToken);
            await _inner.FlushAsync(cancellationToken);
            return;
        }

        // Независимый base64-чанк с padding'ом — фрейм уходит клиенту целиком сразу
        var b64 = Convert.ToBase64String(buffer.Span);
        var bytes = Encoding.ASCII.GetBytes(b64);
        await _inner.WriteAsync(bytes, cancellationToken);
        await _inner.FlushAsync(cancellationToken);
    }

    protected override void Dispose(bool disposing) { /* не закрываем _inner */ }
    public override ValueTask DisposeAsync() => ValueTask.CompletedTask;
}
