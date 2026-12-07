using System.Data.Common;

using BarkFluff.Files.Domain;
using BarkFluff.Files.Features.UploadFile;
using BarkFluff.Files.Host;
using BarkFluff.Files.Persistence;

using MediatR;

using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.Extensions.DependencyInjection;

namespace BarkFluff.Files.Tests.Host;

public class UploadControllerTests : IDisposable
{
    private readonly SqliteConnection _connection;
    private readonly ServiceProvider _provider;
    private readonly Mock<IMediator> _mediator = new();
    private readonly MetricsCollector _metrics = new();
    private readonly ReservationExtensionFailure _claimFailure = new();

    public UploadControllerTests()
    {
        _connection = new SqliteConnection("DataSource=:memory:");
        _connection.Open();

        var services = new ServiceCollection();
        services.AddLogging();
        services.AddDbContext<FilesContext>(options => options.UseSqlite(_connection).AddInterceptors(_claimFailure));
        services.AddSingleton(_mediator.Object);
        services.AddSingleton(_metrics);
        services.AddScoped<UploadedFilesStorage>();
        services.AddScoped<UploadFileOperation>();
        services.AddScoped<UploadController>();
        _provider = services.BuildServiceProvider();

        using var scope = _provider.CreateScope();
        scope.ServiceProvider.GetRequiredService<FilesContext>().Database.EnsureCreated();
    }

    [Fact]
    public async Task UploadFile_RepeatedUpload_ReturnsExistingResultWithoutProcessingAgain()
    {
        var reservation = await ReserveAsync();
        var resultFileId = Guid.NewGuid();
        _mediator
            .Setup(mediator => mediator.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(resultFileId.ToString());

        using (var firstScope = _provider.CreateScope())
        {
            var firstResult = await CreateController(firstScope).UploadFile(reservation.FileId, CreateFile());
            var firstOk = Assert.IsType<OkObjectResult>(firstResult);
            Assert.Equal(resultFileId, Assert.IsType<UploadFileResponse>(firstOk.Value).FileId);
        }

        using (var retryScope = _provider.CreateScope())
        {
            var result = await CreateController(retryScope).UploadFile(reservation.FileId, CreateFile());

            var ok = Assert.IsType<OkObjectResult>(result);
            Assert.Equal(resultFileId, Assert.IsType<UploadFileResponse>(ok.Value).FileId);
        }

        var operation = await ReadOperationAsync(reservation.FileId);
        Assert.Equal(UploadOperationState.Completed, operation.State);
        Assert.Equal(resultFileId, operation.ResultFileId);
        _mediator.Verify(
            mediator => mediator.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()),
            Times.Once);
    }

    [Fact]
    public async Task UploadFile_ProcessingOperation_ReturnsConflictAndRetryAfter()
    {
        var reservation = await ReserveAsync();
        await ClaimAsync(reservation.FileId);

        using var scope = _provider.CreateScope();
        var controller = CreateController(scope);
        var result = await controller.UploadFile(reservation.FileId, CreateFile());

        var conflict = Assert.IsType<ObjectResult>(result);
        Assert.Equal(StatusCodes.Status409Conflict, conflict.StatusCode);
        var status = Assert.IsType<UploadStatusResponse>(conflict.Value);
        Assert.Equal("processing", status.State);
        Assert.InRange(status.RetryAfterSeconds, 1, 5);
        Assert.Equal(status.RetryAfterSeconds.ToString(), controller.Response.Headers.RetryAfter);
    }

    [Fact]
    public async Task UploadFile_FailedProcessing_ReleasesLeaseInFreshScope()
    {
        var reservation = await ReserveAsync();
        _mediator
            .Setup(mediator => mediator.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new InvalidOperationException("upload failed"));

        using (var scope = _provider.CreateScope())
        {
            await Assert.ThrowsAsync<InvalidOperationException>(
                () => CreateController(scope).UploadFile(reservation.FileId, CreateFile()));
        }

        var operation = await ReadOperationAsync(reservation.FileId);
        Assert.Equal(UploadOperationState.Pending, operation.State);
        Assert.Null(operation.LeaseToken);
    }

    [Fact]
    public async Task UploadFile_CancellationReleasesLeaseAndRetryCompletesInFreshScopes()
    {
        var reservation = await ReserveAsync();
        var cancellation = new CancellationTokenSource();
        var resultFileId = Guid.NewGuid();
        var firstAttempt = true;
        _mediator
            .Setup(mediator => mediator.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()))
            .Returns((UploadFileCommand _, CancellationToken token) =>
            {
                if (firstAttempt)
                {
                    firstAttempt = false;
                    cancellation.Cancel();
                    return Task.FromCanceled<string>(token);
                }

                return Task.FromResult(resultFileId.ToString());
            });

        using (var scope = _provider.CreateScope())
        {
            await Assert.ThrowsAnyAsync<OperationCanceledException>(
                () => CreateController(scope, cancellation.Token).UploadFile(reservation.FileId, CreateFile()));
        }

        var released = await ReadOperationAsync(reservation.FileId);
        Assert.Equal(UploadOperationState.Pending, released.State);
        Assert.Null(released.LeaseToken);

        using (var scope = _provider.CreateScope())
        {
            var result = await CreateController(scope).UploadFile(reservation.FileId, CreateFile());
            var ok = Assert.IsType<OkObjectResult>(result);
            Assert.Equal(resultFileId, Assert.IsType<UploadFileResponse>(ok.Value).FileId);
        }

        var completed = await ReadOperationAsync(reservation.FileId);
        Assert.Equal(UploadOperationState.Completed, completed.State);
        Assert.Equal(resultFileId, completed.ResultFileId);
        Assert.Null(completed.LeaseToken);
        _mediator.Verify(
            mediator => mediator.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()),
            Times.Exactly(2));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task UploadFile_FailedReservationExtension_ReleasesAcquiredLeaseAndAllowsRetry(bool cancel)
    {
        var reservation = await ReserveAsync();
        using var cancellation = new CancellationTokenSource();
        _claimFailure.FailNextExtension = () =>
        {
            if (cancel)
            {
                cancellation.Cancel();
                throw new OperationCanceledException(cancellation.Token);
            }
            throw new IOException("reservation extension failed");
        };
        using (var scope = _provider.CreateScope())
        {
            var controller = CreateController(scope, cancellation.Token);
            if (cancel)
                await Assert.ThrowsAnyAsync<OperationCanceledException>(() => controller.UploadFile(reservation.FileId, CreateFile()));
            else
                await Assert.ThrowsAsync<IOException>(() => controller.UploadFile(reservation.FileId, CreateFile()));
        }

        Assert.True(_claimFailure.Triggered);
        var released = await ReadOperationAsync(reservation.FileId);
        Assert.Equal(UploadOperationState.Pending, released.State);
        Assert.Null(released.LeaseToken);
        Assert.Null(released.LeaseExpiresAt);
        _mediator.Verify(m => m.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()), Times.Never);
        _mediator.Setup(m => m.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(reservation.FileId.ToString());
        using (var scope = _provider.CreateScope())
            Assert.IsType<OkObjectResult>(await CreateController(scope).UploadFile(reservation.FileId, CreateFile()));
        Assert.Equal(UploadOperationState.Completed, (await ReadOperationAsync(reservation.FileId)).State);
    }

    [Fact]
    public async Task UploadFile_OpenReadStreamFailure_ReleasesLeaseAndAllowsRetry()
    {
        var reservation = await ReserveAsync();
        var file = new Mock<IFormFile>();
        file.SetupGet(f => f.Length).Returns(3);
        file.SetupGet(f => f.FileName).Returns("test.bin");
        file.Setup(f => f.OpenReadStream()).Throws(new IOException("cannot open stream"));
        using (var scope = _provider.CreateScope())
            await Assert.ThrowsAsync<IOException>(() => CreateController(scope).UploadFile(reservation.FileId, file.Object));

        var released = await ReadOperationAsync(reservation.FileId);
        Assert.Equal(UploadOperationState.Pending, released.State);
        Assert.Null(released.LeaseToken);
        _mediator.Verify(m => m.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()), Times.Never);
        _mediator.Setup(m => m.Send(It.IsAny<UploadFileCommand>(), It.IsAny<CancellationToken>()))
            .ReturnsAsync(reservation.FileId.ToString());
        using (var scope = _provider.CreateScope())
            Assert.IsType<OkObjectResult>(await CreateController(scope).UploadFile(reservation.FileId, CreateFile()));
        Assert.Equal(UploadOperationState.Completed, (await ReadOperationAsync(reservation.FileId)).State);
    }

    [Fact]
    public async Task GetUploadStatus_CompletedOperation_ReturnsActualFileId()
    {
        var reservation = await ReserveAsync();
        var lease = await ClaimAsync(reservation.FileId);
        var resultFileId = Guid.NewGuid();
        await CompleteAsync(reservation.FileId, lease, resultFileId);

        using var scope = _provider.CreateScope();
        var result = await CreateController(scope).GetUploadStatus(reservation.FileId);

        var ok = Assert.IsType<OkObjectResult>(result);
        var status = Assert.IsType<UploadStatusResponse>(ok.Value);
        Assert.Equal(resultFileId, status.FileId);
        Assert.Equal("completed", status.State);
        Assert.Equal(0, status.RetryAfterSeconds);
    }

    private async Task<UploadReservation> ReserveAsync()
    {
        using var scope = _provider.CreateScope();
        return await scope.ServiceProvider.GetRequiredService<UploadedFilesStorage>().ReserveUploadAsync(
            42,
            Guid.NewGuid(),
            UploadFileType.MessageAttachmentDocument,
            DateTime.UtcNow,
            TimeSpan.FromHours(2),
            CancellationToken.None);
    }

    private async Task<Guid> ClaimAsync(Guid uploadId)
    {
        using var scope = _provider.CreateScope();
        var claim = await scope.ServiceProvider.GetRequiredService<UploadedFilesStorage>().ClaimUploadAsync(
            uploadId, DateTime.UtcNow, TimeSpan.FromMinutes(30), CancellationToken.None);
        Assert.Equal(UploadClaimOutcome.Claimed, claim.Outcome);
        return claim.LeaseToken!.Value;
    }

    private async Task CompleteAsync(Guid uploadId, Guid leaseToken, Guid resultFileId)
    {
        using var scope = _provider.CreateScope();
        await scope.ServiceProvider.GetRequiredService<UploadedFilesStorage>().CompleteUploadAsync(
            uploadId, leaseToken, resultFileId, CancellationToken.None);
    }

    private async Task<UploadOperation> ReadOperationAsync(Guid uploadId)
    {
        using var scope = _provider.CreateScope();
        return await scope.ServiceProvider.GetRequiredService<FilesContext>().UploadOperations
            .AsNoTracking()
            .SingleAsync(operation => operation.ReservedFileId == uploadId);
    }

    private static UploadController CreateController(IServiceScope scope, CancellationToken cancellationToken = default)
    {
        return new UploadController(scope.ServiceProvider.GetRequiredService<UploadFileOperation>())
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { RequestAborted = cancellationToken },
            },
        };
    }

    private static FormFile CreateFile()
    {
        return new FormFile(new MemoryStream([1, 2, 3]), 0, 3, "file", "test.bin");
    }

    private sealed class ReservationExtensionFailure : DbCommandInterceptor
    {
        public Action? FailNextExtension { get; set; }
        public bool Triggered { get; private set; }

        public override ValueTask<InterceptionResult<int>> NonQueryExecutingAsync(
            DbCommand command, CommandEventData eventData, InterceptionResult<int> result,
            CancellationToken cancellationToken = default)
        {
            if (FailNextExtension is { } fail && command.CommandText.StartsWith("UPDATE \"UploadedFiles\"", StringComparison.Ordinal))
            {
                FailNextExtension = null;
                Triggered = true;
                fail();
            }
            return ValueTask.FromResult(result);
        }
    }

    public void Dispose()
    {
        _provider.Dispose();
        _connection.Dispose();
    }
}
