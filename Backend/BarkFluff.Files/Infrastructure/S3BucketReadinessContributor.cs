using System.Diagnostics;

using Amazon.S3.Model;

using BarkFluff.GrpcServer;

namespace BarkFluff.Files.Infrastructure;

public sealed class S3BucketReadinessContributor : IBarkFluffReadinessContributor
{
    private static readonly TimeSpan CheckTimeout = TimeSpan.FromSeconds(5);
    private readonly IS3BucketRegistry _registry;

    public S3BucketReadinessContributor(IS3BucketRegistry registry)
    {
        _registry = registry;
    }

    public async Task<DependencyCheck> CheckAsync(CancellationToken cancellationToken = default)
    {
        var buckets = _registry.GetAllBuckets().ToArray();
        if (buckets.Length == 0)
            return new DependencyCheck("S3", "healthy", 0, null);

        var stopwatch = Stopwatch.StartNew();
        foreach (var (bucketName, client) in buckets)
        {
            try
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                timeout.CancelAfter(CheckTimeout);
                await client.ListObjectsV2Async(new ListObjectsV2Request
                {
                    BucketName = bucketName,
                    MaxKeys = 1
                }, timeout.Token);
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception exception)
            {
                var error = exception is OperationCanceledException
                    ? $"bucket '{bucketName}' check timed out"
                    : $"bucket '{bucketName}' is unavailable: {exception.Message}";
                return new DependencyCheck("S3", "down", stopwatch.ElapsedMilliseconds, error);
            }
        }

        return new DependencyCheck("S3", "healthy", stopwatch.ElapsedMilliseconds, null);
    }
}
