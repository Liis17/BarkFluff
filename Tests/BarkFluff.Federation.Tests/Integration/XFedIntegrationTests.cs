using BarkFluff.Federation.Domain.Entities;
using BarkFluff.Federation.Domain.Enums;
using BarkFluff.Federation.Services;
using BarkFluff.Federation.Tests.Infrastructure;
using BarkFluff.Proto.Federation;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Federation;

using FluentAssertions;

using Grpc.Core;

using Microsoft.Extensions.DependencyInjection;

using Moq;

using Org.BouncyCastle.Crypto;
using Org.BouncyCastle.Crypto.Generators;
using Org.BouncyCastle.Crypto.Parameters;
using Org.BouncyCastle.Security;

namespace BarkFluff.Federation.Tests.Integration;

// Критерии готовности этапа 1.3 (docs/rearch/phase-1/step-1.3-xfed-signing.md, Изменение 7.1):
// валидный Ping — OK; битая подпись — Unauthenticated; чужой destination — отказ;
// timestamp за окном — отказ с ClockSkewDetected; заблокированный origin — PermissionDenied.
public class XFedIntegrationTests
{
    private const string PingMethod = "/barkfluff.federation.FederationS2SApi/Ping";
    private const string GetServerKeysMethod = "/barkfluff.federation.FederationS2SApi/GetServerKeys";
    private const string OwnServerName = "node-a.test";
    private const string PeerServerName = "node-b.test";

    private static (byte[] Seed, byte[] Pub) GenerateKeyPair()
    {
        var random = new SecureRandom();
        var kpGen = new Ed25519KeyPairGenerator();
        kpGen.Init(new KeyGenerationParameters(random, 256));
        var kp = kpGen.GenerateKeyPair();
        var priv = (Ed25519PrivateKeyParameters)kp.Private;
        var pub = (Ed25519PublicKeyParameters)kp.Public;
        return (priv.GetEncoded(), pub.GetEncoded());
    }

    [Fact]
    public async Task Ping_ValidSignature_ReturnsOk()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName);
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);

        var client = host.CreateClient();
        var request = new PingRequest { OriginServer = PeerServerName };
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed, PingMethod, request);

        var response = await client.PingAsync(request, headers);

        response.ServerName.Should().Be(OwnServerName);
    }

    [Fact]
    public async Task Ping_MissingHeaders_ThrowsUnauthenticated()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName);
        var client = host.CreateClient();
        var request = new PingRequest { OriginServer = PeerServerName };

        var act = async () => await client.PingAsync(request);

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.Unauthenticated);
    }

    [Fact]
    public async Task Ping_TamperedSignature_ThrowsUnauthenticated()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName);
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);

        var client = host.CreateClient();
        var request = new PingRequest { OriginServer = PeerServerName };
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed, PingMethod, request);

        var signatureEntry = headers.First(m => m.Key == XFedHeaders.Signature);
        var badSignature = Convert.FromBase64String(signatureEntry.Value);
        badSignature[0] ^= 0xFF;
        headers.Remove(signatureEntry);
        headers.Add(XFedHeaders.Signature, Convert.ToBase64String(badSignature));

        var act = async () => await client.PingAsync(request, headers);

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.Unauthenticated);
    }

    [Fact]
    public async Task Ping_WrongDestination_ThrowsUnauthenticated()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName);
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);

        var client = host.CreateClient();
        var request = new PingRequest { OriginServer = PeerServerName };
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, "someone-else.test", "ed25519:1", seed, PingMethod, request);

        var act = async () => await client.PingAsync(request, headers);

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.Unauthenticated);
    }

    [Fact]
    public async Task Ping_TimestampOutsideWindow_ThrowsUnauthenticatedWithClockSkewCode()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName, signatureWindowSeconds: 60);
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);

        var client = host.CreateClient();
        var request = new PingRequest { OriginServer = PeerServerName };
        var staleTimestamp = DateTimeOffset.UtcNow.AddMinutes(-10).ToUnixTimeMilliseconds();
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed, PingMethod, request, staleTimestamp);

        var act = async () => await client.PingAsync(request, headers);

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.Unauthenticated);
        ex.Which.Trailers.GetValue("x-error-code").Should().Be(new ClockSkewDetectedException().ErrorCode);
    }

    [Fact]
    public async Task Ping_BlockedOrigin_ThrowsPermissionDenied()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName);
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub, status: KnownServerStatus.Blocked);

        var client = host.CreateClient();
        var request = new PingRequest { OriginServer = PeerServerName };
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed, PingMethod, request);

        var act = async () => await client.PingAsync(request, headers);

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.PermissionDenied);
    }

    [Fact]
    public async Task GetServerKeys_ExemptFromSignatureCheck_Succeeds()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName);
        var client = host.CreateClient();

        var response = await client.GetServerKeysAsync(new GetServerKeysRequest());

        response.ServerName.Should().Be(OwnServerName);
    }

    // P1-04: при Federation:Enabled=false нода не принимает S2S-трафик — включая bootstrap GetServerKeys.
    [Fact]
    public async Task Ping_FederationDisabled_ThrowsFailedPrecondition()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName, enabled: false);
        var client = host.CreateClient();

        var act = async () => await client.PingAsync(new PingRequest { OriginServer = PeerServerName });

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.FailedPrecondition);
        ex.Which.Trailers.GetValue("x-error-code").Should().Be(new FederationNotConfiguredException().ErrorCode);
    }

    [Fact]
    public async Task GetServerKeys_FederationDisabled_ThrowsFailedPrecondition()
    {
        await using var host = await FederationTestHost.CreateAsync(OwnServerName, enabled: false);
        var client = host.CreateClient();

        var act = async () => await client.GetServerKeysAsync(new GetServerKeysRequest());

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.FailedPrecondition);
    }

    // P1-05: при пустом Federation:ServerName GetServerKeys не отдаёт ключи (нода не сконфигурирована).
    [Fact]
    public async Task GetServerKeys_EmptyServerName_ThrowsFailedPrecondition()
    {
        await using var host = await FederationTestHost.CreateAsync(ownServerName: "");
        var client = host.CreateClient();

        var act = async () => await client.GetServerKeysAsync(new GetServerKeysRequest());

        var ex = await act.Should().ThrowAsync<RpcException>();
        ex.Which.StatusCode.Should().Be(StatusCode.FailedPrecondition);
    }

    [Fact]
    public async Task GetUserProfile_ThroughSignedRpc_ReturnsProfile()
    {
        var users = new Mock<UsersServerApi.UsersServerApiClient>();
        users.Setup(c => c.GetFederatedProfileAsync(
                It.Is<GetFederatedProfileRequest>(r => r.Username == "alice"),
                null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new GetFederatedProfileResponse
            {
                Found = true, Uuid = Guid.NewGuid().ToString(), Username = "alice", FirstName = "Alice",
            }));
        await using var host = await FederationTestHost.CreateAsync(OwnServerName,
            configureServices: services => services.AddSingleton(users.Object));
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);
        var request = new GetUserProfileRequest { Username = "alice" };
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed,
            "/barkfluff.federation.FederationS2SApi/GetUserProfile", request);

        var response = await host.CreateClient().GetUserProfileAsync(request, headers);

        response.Found.Should().BeTrue();
        response.Username.Should().Be("alice");
        response.FirstName.Should().Be("Alice");
    }

    [Fact]
    public async Task FetchFile_ThroughSignedRpc_DeniesUnauthorizedAttachment()
    {
        var files = new Mock<FilesServerApi.FilesServerApiClient>();
        files.Setup(c => c.GetFileDataAsync(
                It.IsAny<GetFileDataRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new GetFileDataResponse
            {
                FileInfo = new UploadFileInfo { Type = UploadFileType.MessageAttachmentDocument },
            }));
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        messages.Setup(c => c.CheckFileFederationAccessAsync(
                It.IsAny<CheckFileFederationAccessRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new CheckFileFederationAccessResponse { Allowed = false }));
        await using var host = await FederationTestHost.CreateAsync(OwnServerName,
            configureServices: services =>
            {
                services.AddSingleton(files.Object);
                services.AddSingleton(messages.Object);
            });
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);
        var request = new FetchFileRequest { FileId = "private-file" };
        var headers = SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed,
            "/barkfluff.federation.FederationS2SApi/FetchFile", request);
        using var call = host.CreateClient().FetchFile(request, headers);

        var act = async () => await call.ResponseStream.MoveNext(CancellationToken.None);

        var exception = await act.Should().ThrowAsync<RpcException>();
        exception.Which.StatusCode.Should().Be(StatusCode.PermissionDenied);
        files.Verify(c => c.FetchFileStream(
            It.IsAny<FetchFileStreamRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task DeliverEvents_ThroughSeparateSignedRpcs_ImportsOnlyOnce()
    {
        var messages = new Mock<MessagesServerApi.MessagesServerApiClient>();
        messages.Setup(c => c.ImportFederatedMessageAsync(
                It.IsAny<ImportFederatedMessageRequest>(), null, null, It.IsAny<CancellationToken>()))
            .Returns(TestHelpers.UnaryCall(new ImportFederatedMessageResponse()));
        await using var host = await FederationTestHost.CreateAsync(OwnServerName,
            configureServices: services => services.AddSingleton(messages.Object));
        var (seed, pub) = GenerateKeyPair();
        await host.SeedPeerAsync(PeerServerName, pub);
        var evt = new FederationEvent
        {
            EventId = Guid.NewGuid().ToString(), OriginServer = PeerServerName,
            OriginTsMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            NewMessage = new NewMessagePayload
            {
                ChatId = Guid.NewGuid().ToString(), FederatedMessageId = Guid.NewGuid().ToString(),
                Sender = new FederatedUser { Uuid = Guid.NewGuid().ToString(), ServerName = PeerServerName },
            },
        };
        EventSigner.Sign(evt, new FederationSigningKey
        {
            KeyId = "ed25519:1", PrivateKeySeed = seed, PublicKey = pub,
        });
        var request = new DeliverEventsRequest();
        request.Events.Add(evt);
        var client = host.CreateClient();
        var first = await client.DeliverEventsAsync(request,
            SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed,
                "/barkfluff.federation.FederationS2SApi/DeliverEvents", request));
        var repeated = await client.DeliverEventsAsync(request,
            SignedRequestBuilder.BuildHeaders(PeerServerName, OwnServerName, "ed25519:1", seed,
                "/barkfluff.federation.FederationS2SApi/DeliverEvents", request));

        first.Results.Should().ContainSingle().Which.Status.Should().Be(EventStatus.Ok);
        repeated.Results.Should().ContainSingle().Which.Status.Should().Be(EventStatus.AlreadyProcessed);
        messages.Verify(c => c.ImportFederatedMessageAsync(
            It.IsAny<ImportFederatedMessageRequest>(), null, null, It.IsAny<CancellationToken>()), Times.Once);
    }

}
