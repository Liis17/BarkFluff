extern alias files;

using System.Net;
using System.Net.Http.Headers;

using BarkFluff.Files.Domain;
using BarkFluff.Files.Features.DownloadFile;
using BarkFluff.Files.Host;
using BarkFluff.Files.Infrastructure;
using BarkFluff.Proto.Users;

using Google.Protobuf;

using Grpc.Core;

using MediatR;

using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

using FederationInternalApi = files::BarkFluff.Proto.FederationInternal.FederationInternalApi;
using FetchFileChunk = files::BarkFluff.Proto.Federation.FetchFileChunk;
using FetchRemoteFileRequest = files::BarkFluff.Proto.FederationInternal.FetchRemoteFileRequest;

namespace BarkFluff.Files.Tests.Host;

/// <summary>
/// <c>GET /download/{id}</c> на настоящем Kestrel: заголовки, тело, учёт в OnCompleted и отмена
/// клиентом на <see cref="DefaultHttpContext"/> не видны.
/// </summary>
public class DownloadFileHttpTests : IAsyncLifetime
{
    private static readonly byte[] Content = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9];
    private static readonly TimeSpan Timeout = TimeSpan.FromSeconds(20);

    private readonly TestHelper _helper = new();
    private readonly MetricsCollector _metrics = new();
    private readonly Mock<ILogger<FilesController>> _logger = new();
    private readonly Mock<FederationInternalApi.FederationInternalApiClient> _federation = new();
    private readonly TaskCompletionSource _requestFinished = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly List<S3Stream> _s3Streams = [];
    private CancellationToken _requestAborted;
    private IHost _host = null!;
    private HttpClient _client = null!;

    // Как и поток S3, не поддерживает Seek: иначе MVC сам подставил бы Content-Length.
    private sealed class S3Stream(byte[] data, bool stallAtEnd = false) : MemoryStream(data)
    {
        public bool Disposed { get; private set; }
        public override bool CanSeek => false;

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            var read = await base.ReadAsync(buffer, cancellationToken);
            if (read == 0 && stallAtEnd)
                await Task.Delay(System.Threading.Timeout.Infinite, cancellationToken);
            return read;
        }

        protected override void Dispose(bool disposing)
        {
            Disposed = true;
            base.Dispose(disposing);
        }
    }

    private sealed class ChunkReader(Func<int, CancellationToken, Task<FetchFileChunk?>> next)
        : IAsyncStreamReader<FetchFileChunk>
    {
        private int _index;
        public FetchFileChunk Current { get; private set; } = null!;

        public async Task<bool> MoveNext(CancellationToken cancellationToken)
        {
            var chunk = await next(_index++, cancellationToken);
            if (chunk is null) return false;
            Current = chunk;
            return true;
        }
    }

    public async Task InitializeAsync()
    {
        _helper.S3BucketRegistryMock.Setup(r => r.GetBucketName(It.IsAny<UploadFileType>())).Returns("files");
        _helper.S3BucketRegistryMock.Setup(r => r.GetBadgeImageBucketName()).Returns("badges");
        _helper.S3UploaderMock.Setup(u => u.DownloadAsync(It.IsAny<string>(), It.IsAny<string>()))
            .ReturnsAsync(() => OpenS3(Content));
        _helper.S3UploaderMock.Setup(u => u.DownloadRangeAsync(
                It.IsAny<string>(), It.IsAny<string>(), It.IsAny<long>(), It.IsAny<long?>()))
            .ReturnsAsync((string _, string _, long from, long? to) =>
                new S3ObjectRange(OpenS3(Content[(int)from..(int)(to ?? Content.Length)]), Content.Length, null));

        var handler = new DownloadFileCommandHandler(
            _helper.UploadedFilesStorage, _helper.S3UploaderMock.Object, _helper.S3BucketRegistryMock.Object,
            _helper.TempFilesStorage, _helper.BadgeImagesStorage,
            TestHelper.CreateLogger<DownloadFileCommandHandler>());
        var mediator = new Mock<IMediator>();
        mediator.Setup(m => m.Send(It.IsAny<IRequest<DownloadFileResult>>(), It.IsAny<CancellationToken>()))
            .Returns((IRequest<DownloadFileResult> command, CancellationToken token) =>
                handler.Handle((DownloadFileCommand)command, token));

        _host = await new HostBuilder().ConfigureWebHost(web =>
        {
            web.UseKestrel(options => options.Listen(IPAddress.Loopback, 0));
            web.ConfigureServices(services =>
            {
                services.AddControllers().AddApplicationPart(typeof(FilesController).Assembly);
                services.AddSingleton(mediator.Object);
                services.AddSingleton(_helper.TempFilesStorage);
                services.AddSingleton(_metrics);
                services.AddSingleton(_logger.Object);
                services.AddSingleton(_federation.Object);
                services.AddSingleton(Mock.Of<UsersServerApi.UsersServerApiClient>());
                services.AddSingleton<FederatedDownloadService>();
            });
            web.Configure(app =>
            {
                app.Use(async (context, next) =>
                {
                    _requestAborted = context.RequestAborted;
                    try { await next(); }
                    finally { _requestFinished.TrySetResult(); }
                });
                app.UseRouting();
                app.UseEndpoints(endpoints => endpoints.MapControllers());
            });
        }).StartAsync();

        var address = _host.Services.GetRequiredService<IServer>()
            .Features.Get<IServerAddressesFeature>()!.Addresses.Single();
        _client = new HttpClient { BaseAddress = new Uri(address), Timeout = Timeout };
    }

    public async Task DisposeAsync()
    {
        _client.Dispose();
        await _host.StopAsync();
        _host.Dispose();
    }

    private S3Stream OpenS3(byte[] data, bool stallAtEnd = false)
    {
        var stream = new S3Stream(data, stallAtEnd);
        _s3Streams.Add(stream);
        return stream;
    }

    private async Task<Guid> SeedVideoLink()
    {
        var file = await _helper.SeedFile(
            type: UploadFileType.MessageAttachmentVideo, etag: "etag", filename: "clip.mp4", size: Content.Length);
        return (await _helper.SeedTempFile(file.Id)).Id;
    }

    private async Task<Guid> SeedFederatedLink()
    {
        var link = new TempFile
        {
            Id = Guid.NewGuid(),
            OriginalFileId = Guid.NewGuid(),
            ExpiresAt = DateTime.UtcNow.AddHours(1),
            OriginServer = "peer.test",
            FileName = "clip.mp4",
            SizeBytes = Content.Length,
        };
        _helper.DbContext.TempFiles.Add(link);
        await _helper.DbContext.SaveChangesAsync();
        _helper.DetachAll();
        return link.Id;
    }

    private void SetupOrigin(Func<FetchRemoteFileRequest, int, CancellationToken, Task<FetchFileChunk?>> next)
        => _federation.Setup(c => c.FetchRemoteFile(
                It.IsAny<FetchRemoteFileRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((FetchRemoteFileRequest request, Metadata _, DateTime? _, CancellationToken _) =>
                new AsyncServerStreamingCall<FetchFileChunk>(
                    new ChunkReader((index, token) => next(request, index, token)),
                    Task.FromResult(new Metadata()), () => Status.DefaultSuccess, () => [], () => { }));

    private Task<HttpResponseMessage> Get(
        Guid id, string? range = null, string? ifRange = null, CancellationToken cancellationToken = default)
    {
        var request = new HttpRequestMessage(HttpMethod.Get, $"/download/{id}");
        if (range is not null) request.Headers.TryAddWithoutValidation("Range", range);
        if (ifRange is not null) request.Headers.TryAddWithoutValidation("If-Range", ifRange);
        return _client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken);
    }

    // Остановка хоста дожидается OnCompleted, поэтому счётчики после неё окончательные.
    private async Task<IReadOnlyDictionary<string, long>> StopAndReadMetrics()
    {
        await _host.StopAsync();
        return new Dictionary<string, long>(_metrics.SnapshotAndReset());
    }

    [Theory]
    [InlineData("bytes=0-", 0, 10)]   // первый запрос плеера
    [InlineData("bytes=3-5", 3, 6)]
    [InlineData("bytes=8-", 8, 10)]
    [InlineData("bytes=-3", 7, 10)]
    [InlineData("bytes=5-100", 5, 10)]
    public async Task LocalFile_Range_ReturnsRequestedPart(string range, int from, int to)
    {
        var id = await SeedVideoLink();

        using var response = await Get(id, range);
        var body = await response.Content.ReadAsByteArrayAsync();

        response.StatusCode.Should().Be(HttpStatusCode.PartialContent);
        response.Content.Headers.ContentRange.Should().Be(new ContentRangeHeaderValue(from, to - 1, Content.Length));
        response.Content.Headers.ContentLength.Should().Be(to - from);
        response.Headers.AcceptRanges.Should().Equal("bytes");
        response.Content.Headers.ContentType!.MediaType.Should().Be("video/mp4");
        response.Content.Headers.ContentDisposition!.FileName.Should().Be("clip.mp4");
        body.Should().Equal(Content[from..to]);

        var metrics = await StopAndReadMetrics();
        metrics["files_downloaded"].Should().Be(1);
        metrics["download_bytes_total"].Should().Be(to - from);
        _s3Streams.Should().ContainSingle().Which.Disposed.Should().BeTrue();
    }

    [Fact]
    public async Task LocalFile_RangeBeyondEnd_Returns416WithTotalSize()
    {
        var id = await SeedVideoLink();

        using var response = await Get(id, "bytes=10-");

        response.StatusCode.Should().Be(HttpStatusCode.RequestedRangeNotSatisfiable);
        response.Content.Headers.GetValues("Content-Range").Should().Equal("bytes */10");
        _s3Streams.Should().BeEmpty();
        (await StopAndReadMetrics()).Should().NotContainKeys("files_downloaded", "files_download_errors");
    }

    [Theory]
    [InlineData(null, null)]
    [InlineData("bytes=3-5", "\"etag\"")] // валидатор не выдавали, сверить If-Range не с чем
    public async Task LocalFile_NoUsableRange_ReturnsWholeFile(string? range, string? ifRange)
    {
        var id = await SeedVideoLink();

        using var response = await Get(id, range, ifRange);

        response.StatusCode.Should().Be(HttpStatusCode.OK);
        response.Headers.AcceptRanges.Should().Equal("bytes");
        response.Content.Headers.ContentDisposition!.FileName.Should().Be("clip.mp4");
        (await response.Content.ReadAsByteArrayAsync()).Should().Equal(Content);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task PreviewAndBadge_IgnoreRange(bool preview)
    {
        var id = Guid.NewGuid();
        // Размер в записи относится к оригиналу: по нему диапазон превью считать нельзя.
        if (preview)
            await _helper.SeedFile(type: UploadFileType.MessageAttachmentVideo, etag: "etag", size: 5000, previewId: id);
        else
            await _helper.SeedBadgeImage(id: id);

        using var response = await Get(id, "bytes=3-5");

        response.StatusCode.Should().Be(HttpStatusCode.OK);
        response.Headers.AcceptRanges.Should().BeEmpty();
        (await response.Content.ReadAsByteArrayAsync()).Should().Equal(Content);
    }

    [Fact]
    public async Task FederatedFile_Range_ReturnsRequestedPart()
    {
        var id = await SeedFederatedLink();
        SetupOrigin((request, index, _) => Task.FromResult(index switch
        {
            0 => new FetchFileChunk { TotalSize = Content.Length, ContentType = "video/mp4" },
            1 => new FetchFileChunk
            {
                Data = ByteString.CopyFrom(Content[(int)request.RangeFrom..(int)request.RangeTo]),
            },
            _ => null,
        }));

        using var response = await Get(id, "bytes=3-5");

        response.StatusCode.Should().Be(HttpStatusCode.PartialContent);
        response.Content.Headers.ContentRange.Should().Be(new ContentRangeHeaderValue(3, 5, Content.Length));
        (await response.Content.ReadAsByteArrayAsync()).Should().Equal(3, 4, 5);
    }

    [Fact]
    public async Task FederatedFile_OriginRateLimit_Returns503WithRetryAfter()
    {
        var id = await SeedFederatedLink();
        SetupOrigin((_, _, _) => throw new RpcException(new Status(StatusCode.ResourceExhausted, "лимит")));

        using var response = await Get(id);

        response.StatusCode.Should().Be(HttpStatusCode.ServiceUnavailable);
        response.Headers.RetryAfter!.Delta.Should().BePositive();
        (await StopAndReadMetrics()).Should().NotContainKey("fed_download_total.denied");
    }

    [Theory]
    [InlineData(null)]
    [InlineData("bytes=0-")]
    public async Task LocalFile_ClientLeavesMidBody_IsNotAnError(string? range)
    {
        var id = await SeedVideoLink();
        _helper.S3UploaderMock.Setup(u => u.DownloadAsync(It.IsAny<string>(), It.IsAny<string>()))
            .ReturnsAsync(() => OpenS3(Content[..5], stallAtEnd: true));
        _helper.S3UploaderMock.Setup(u => u.DownloadRangeAsync(
                It.IsAny<string>(), It.IsAny<string>(), It.IsAny<long>(), It.IsAny<long?>()))
            .ReturnsAsync(() => new S3ObjectRange(OpenS3(Content[..5], stallAtEnd: true), Content.Length, null));

        var response = await Get(id, range);
        response.Dispose();

        await AssertCancellationIsNotAnError();
        _s3Streams.Should().ContainSingle().Which.Disposed.Should().BeTrue();
    }

    [Fact]
    public async Task LocalFile_FailureAfterClientLeft_IsNotAnError()
    {
        var id = await SeedVideoLink();
        var opening = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        _helper.S3UploaderMock.Setup(u => u.DownloadRangeAsync(
                It.IsAny<string>(), It.IsAny<string>(), It.IsAny<long>(), It.IsAny<long?>()))
            .Returns(async () =>
            {
                opening.SetResult();
                await WaitForAbort();
                throw new IOException("S3 оборвал соединение");
            });

        await LeaveWhile(id, opening.Task);

        await AssertCancellationIsNotAnError();
    }

    [Theory]
    [InlineData(true)]  // так отмену отдаёт grpc-dotnet
    [InlineData(false)]
    public async Task FederatedFile_ClientLeavesBeforeFirstChunk_IsNotAnError(bool asRpcException)
    {
        var id = await SeedFederatedLink();
        var opening = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        SetupOrigin(async (_, _, _) =>
        {
            opening.SetResult();
            await WaitForAbort();
            throw asRpcException
                ? new RpcException(new Status(StatusCode.Cancelled, "отмена"))
                : new OperationCanceledException();
        });

        await LeaveWhile(id, opening.Task);

        await AssertCancellationIsNotAnError();
    }

    private async Task WaitForAbort()
    {
        var aborted = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var registration = _requestAborted.Register(() => aborted.TrySetResult());
        await aborted.Task.WaitAsync(Timeout);
    }

    private async Task LeaveWhile(Guid id, Task serverReached)
    {
        using var client = new CancellationTokenSource();
        var request = Get(id, "bytes=0-", cancellationToken: client.Token);
        await serverReached.WaitAsync(Timeout);
        await client.CancelAsync();
        await ((Func<Task>)(() => request)).Should().ThrowAsync<OperationCanceledException>();
    }

    private async Task AssertCancellationIsNotAnError()
    {
        await _requestFinished.Task.WaitAsync(Timeout);
        (await StopAndReadMetrics()).Should().NotContainKeys(
            "files_download_errors", "fed_download_total.denied", "files_downloaded");
        _logger.Invocations.Where(i => i.Arguments.Count > 0 && LogLevel.Error.Equals(i.Arguments[0]))
            .Should().BeEmpty();
    }
}
