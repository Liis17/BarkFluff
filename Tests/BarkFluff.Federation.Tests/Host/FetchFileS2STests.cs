using BarkFluff.Federation.Features.FederationS2SApi;
using BarkFluff.Federation.Services;
using BarkFluff.Federation.Tests.Infrastructure;
using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Federation;
using BarkFluff.Proto.Messages;

using Google.Protobuf;

using Grpc.Core;

using Moq;

namespace BarkFluff.Federation.Tests.Host;

public class FetchFileS2STests
{
    private const string Origin = "peer.test";

    private sealed class FakeStreamReader<T>(IReadOnlyList<T> items) : IAsyncStreamReader<T>
    {
        private int _index = -1;

        public T Current { get; private set; } = default!;

        public Task<bool> MoveNext(CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (++_index >= items.Count)
                return Task.FromResult(false);

            Current = items[_index];
            return Task.FromResult(true);
        }
    }

    private sealed class CollectingStreamWriter : IServerStreamWriter<FetchFileChunk>
    {
        public List<FetchFileChunk> Written { get; } = [];
        public WriteOptions? WriteOptions { get; set; }

        public Task WriteAsync(FetchFileChunk message)
        {
            Written.Add(message);
            return Task.CompletedTask;
        }

        public Task WriteAsync(FetchFileChunk message, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            Written.Add(message);
            return Task.CompletedTask;
        }
    }

    private static (FetchFileHandler Handler, Mock<FilesServerApi.FilesServerApiClient> Files,
        Mock<MessagesServerApi.MessagesServerApiClient> Messages) Create()
    {
        var context = TestHelpers.CreateContext();
        var files = new Mock<FilesServerApi.FilesServerApiClient>();
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        var handler = new FetchFileHandler(
            TestHelpers.CreateFederationSwitch(),
            new OriginBlocklist(context),
            new FakeFetchFileRateLimiter(),
            files.Object,
            messages.Object,
            new MetricsCollector());

        return (handler, files, messages);
    }

    private static AsyncServerStreamingCall<FileStreamChunk> FileStream(params FileStreamChunk[] chunks)
        => new(
            new FakeStreamReader<FileStreamChunk>(chunks),
            Task.FromResult(new Metadata()),
            () => Status.DefaultSuccess,
            () => new Metadata(),
            () => { });

    private static void AllowMessageAttachment(
        Mock<FilesServerApi.FilesServerApiClient> files,
        Mock<MessagesServerApi.MessagesServerApiClient> messages,
        bool allowed)
    {
        files.Setup(c => c.GetFileDataAsync(
                It.IsAny<GetFileDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new GetFileDataResponse
            {
                FileInfo = new UploadFileInfo { Type = UploadFileType.MessageAttachmentDocument },
            }));
        messages.Setup(c => c.CheckFileFederationAccessAsync(
                It.IsAny<CheckFileFederationAccessRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new CheckFileFederationAccessResponse { Allowed = allowed }));
    }

    [Fact]
    public async Task FetchFile_AuthorizedAttachment_ForwardsRequestedRangeAndChunks()
    {
        var (handler, files, messages) = Create();
        AllowMessageAttachment(files, messages, allowed: true);
        files.Setup(c => c.FetchFileStream(
                It.IsAny<FetchFileStreamRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(FileStream(
                new FileStreamChunk { TotalSize = 100, ContentType = "application/pdf" },
                new FileStreamChunk { Data = ByteString.CopyFromUtf8("bytes") }));
        var writer = new CollectingStreamWriter();

        await handler.FetchFile(
            new FetchFileRequest { FileId = "file-1", RangeFrom = 10, RangeTo = 20 },
            writer,
            TestHelpers.CreateCallContext(Origin));

        files.Verify(c => c.FetchFileStream(
            It.Is<FetchFileStreamRequest>(r =>
                r.FileId == "file-1" && r.RangeFrom == 10 && r.RangeTo == 20),
            null, null, It.IsAny<CancellationToken>()), Times.Once);
        messages.Verify(c => c.CheckFileFederationAccessAsync(
            It.Is<CheckFileFederationAccessRequest>(r =>
                r.FileId == "file-1" && r.RequestingServer == Origin),
            null, null, It.IsAny<CancellationToken>()), Times.Once);
        writer.Written.Should().HaveCount(2);
        writer.Written[0].TotalSize.Should().Be(100);
        writer.Written[0].ContentType.Should().Be("application/pdf");
        writer.Written[1].Data.ToStringUtf8().Should().Be("bytes");
    }

    [Fact]
    public async Task FetchFile_DeniedAttachment_RejectsBeforeOpeningFileStream()
    {
        var (handler, files, messages) = Create();
        AllowMessageAttachment(files, messages, allowed: false);
        var writer = new CollectingStreamWriter();

        var act = () => handler.FetchFile(
            new FetchFileRequest { FileId = "private-file" },
            writer,
            TestHelpers.CreateCallContext(Origin));

        var exception = await act.Should().ThrowAsync<RpcException>();

        exception.Which.StatusCode.Should().Be(StatusCode.PermissionDenied);
        writer.Written.Should().BeEmpty();
        files.Verify(c => c.FetchFileStream(
            It.IsAny<FetchFileStreamRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task FetchFile_DeniedAvatarUsesAvatarAccessCheck()
    {
        var (handler, files, messages) = Create();
        files.Setup(c => c.GetFileDataAsync(
                It.IsAny<GetFileDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new GetFileDataResponse
            {
                FileInfo = new UploadFileInfo { Type = UploadFileType.UserAvatar },
            }));
        files.Setup(c => c.CheckFedAvatarAccessAsync(
                It.IsAny<CheckFedAvatarAccessRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new CheckFedAvatarAccessResponse { Allowed = false }));
        var writer = new CollectingStreamWriter();

        var act = () => handler.FetchFile(
            new FetchFileRequest { FileId = "private-avatar" },
            writer,
            TestHelpers.CreateCallContext(Origin));

        var exception = await act.Should().ThrowAsync<RpcException>();

        exception.Which.StatusCode.Should().Be(StatusCode.PermissionDenied);
        files.Verify(c => c.CheckFedAvatarAccessAsync(
            It.Is<CheckFedAvatarAccessRequest>(r => r.FileId == "private-avatar"),
            null, null, It.IsAny<CancellationToken>()), Times.Once);
        messages.Verify(c => c.CheckFileFederationAccessAsync(
            It.IsAny<CheckFileFederationAccessRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
        files.Verify(c => c.FetchFileStream(
            It.IsAny<FetchFileStreamRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
    }
}
