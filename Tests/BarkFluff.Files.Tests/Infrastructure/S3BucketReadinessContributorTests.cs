using Amazon.S3;
using Amazon.S3.Model;

using BarkFluff.Files.Infrastructure;

namespace BarkFluff.Files.Tests.Infrastructure;

public sealed class S3BucketReadinessContributorTests
{
    [Fact]
    public async Task Unavailable_configured_bucket_is_down()
    {
        var client = new Mock<IAmazonS3>();
        client.Setup(s3 => s3.ListObjectsV2Async(It.IsAny<ListObjectsV2Request>(), It.IsAny<CancellationToken>()))
            .ThrowsAsync(new AmazonS3Exception("S3 unavailable"));
        var contributor = CreateContributor(("profile-pictures", client.Object));

        var result = await contributor.CheckAsync();

        Assert.Equal("S3", result.Name);
        Assert.Equal("down", result.Status);
        Assert.Contains("profile-pictures", result.Error);
        client.Verify(s3 => s3.ListBucketsAsync(It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task Bucket_check_uses_bounded_object_listing_without_list_buckets_permission()
    {
        var client = new Mock<IAmazonS3>();
        client.Setup(s3 => s3.ListObjectsV2Async(
                It.Is<ListObjectsV2Request>(request => request.BucketName == "profile-pictures" && request.MaxKeys == 1),
                It.IsAny<CancellationToken>()))
            .ReturnsAsync(new ListObjectsV2Response());
        var contributor = CreateContributor(("profile-pictures", client.Object));

        var result = await contributor.CheckAsync();

        Assert.Equal("healthy", result.Status);
        client.Verify(s3 => s3.ListBucketsAsync(It.IsAny<CancellationToken>()), Times.Never);
    }

    private static S3BucketReadinessContributor CreateContributor(params (string Bucket, IAmazonS3 Client)[] buckets)
    {
        var registry = new Mock<IS3BucketRegistry>();
        registry.Setup(r => r.GetAllBuckets()).Returns(buckets.Select(bucket => (bucket.Bucket, bucket.Client)));
        return new S3BucketReadinessContributor(registry.Object);
    }
}
