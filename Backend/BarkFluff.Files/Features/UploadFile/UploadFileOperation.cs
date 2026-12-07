using BarkFluff.Files.Persistence;
using BarkFluff.GrpcServer.Metrics;

using MediatR;

namespace BarkFluff.Files.Features.UploadFile;

public sealed class UploadFileOperation
{
    private static readonly TimeSpan ProcessingLease = TimeSpan.FromMinutes(35);

    private readonly IMediator _mediator;
    private readonly UploadedFilesStorage _filesStorage;
    private readonly MetricsCollector _metrics;

    public UploadFileOperation(
        IMediator mediator,
        UploadedFilesStorage filesStorage,
        MetricsCollector metrics)
    {
        _mediator = mediator;
        _filesStorage = filesStorage;
        _metrics = metrics;
    }

    public async Task<UploadClaimResult> UploadAsync(
        Guid uploadId,
        Func<Stream> openReadStream,
        string fileName,
        long fileSize,
        CancellationToken cancellationToken)
    {
        var claim = await _filesStorage.ClaimUploadAsync(
            uploadId, DateTime.UtcNow, ProcessingLease, cancellationToken);

        if (claim.Outcome != UploadClaimOutcome.Claimed)
            return claim;

        var leaseToken = claim.LeaseToken!.Value;

        try
        {
            using var command = new UploadFileCommand
            {
                FileId = uploadId,
                LeaseToken = leaseToken,
                FileStream = openReadStream(),
                FileName = fileName,
                FileSize = fileSize,
            };

            var result = await _mediator.Send(command, cancellationToken);
            var resultFileId = Guid.Parse(result);
            await _filesStorage.CompleteUploadAsync(
                uploadId, leaseToken, resultFileId, cancellationToken);

            _metrics.Increment("files_uploaded");
            _metrics.Add("upload_bytes_total", fileSize);
            _metrics.Add("file_traffic_bytes_total", fileSize);

            return claim with
            {
                Outcome = UploadClaimOutcome.Completed,
                ResultFileId = resultFileId,
                LeaseToken = null,
            };
        }
        catch
        {
            _metrics.Increment("files_upload_errors");
            await _filesStorage.ReleaseUploadAsync(uploadId, leaseToken, CancellationToken.None);
            throw;
        }
    }

    public Task<UploadStatusResult?> GetStatusAsync(Guid uploadId, CancellationToken cancellationToken)
        => _filesStorage.GetUploadStatusAsync(uploadId, DateTime.UtcNow, cancellationToken);
}
