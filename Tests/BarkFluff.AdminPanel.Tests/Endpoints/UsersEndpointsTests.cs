using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Endpoints;
using Barkfluff.AdminPanel.Middleware;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Services;

using BarkFluff.Proto.Files;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;
using Grpc.Core;
using Google.Protobuf.WellKnownTypes;

using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;

using Moq;

using System.Net;
using System.Net.Http.Json;
using System.Text.Json;

using Xunit;

namespace Barkfluff.AdminPanel.Tests.Endpoints;

[Collection("LiteDb")]
public sealed class UsersEndpointsTests : IDisposable
{
    private const long OwnerId = 100;
    private const long SupportId = 200;
    private const long UserId = 42;

    private readonly string _directory = Path.Combine(Path.GetTempPath(), $"adminpanel-users-endpoints-{Guid.NewGuid():N}");
    private readonly TokenDbContext _tokenDb;
    private readonly WebApplication _app;
    private readonly HttpClient _client;
    private readonly TokenService _tokenService;
    private readonly AdminService _adminService;
    private readonly StepUpService _stepUpService;
    private readonly Mock<UsersServerApi.UsersServerApiClient> _usersClient = new();
    private readonly Mock<FilesServerApi.FilesServerApiClient> _filesClient = new();
    private readonly Mock<IdentityServerApi.IdentityServerApiClient> _identityClient = new();
    private readonly Guid _ownerToken;
    private SetAccountRestrictionServerRequest? _lastRestrictionRequest;
    private SearchUsersServerRequest? _lastSearchRequest;

    public UsersEndpointsTests()
    {
        Directory.CreateDirectory(_directory);
        _tokenDb = new TokenDbContext(Options.Create(new LiteDbSettings
        {
            Path = Path.Combine(_directory, "tokens.db")
        }));
        var auditDb = new AuditDbContext(Options.Create(new AuditDbSettings
        {
            Path = Path.Combine(_directory, "audit.db")
        }));

        ConfigureClients();

        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        builder.Services.AddSingleton(_tokenDb);
        builder.Services.AddSingleton(auditDb);
        builder.Services.AddSingleton(_usersClient.Object);
        builder.Services.AddSingleton(_filesClient.Object);
        builder.Services.AddSingleton(_identityClient.Object);
        builder.Services.AddSingleton<TokenService>();
        builder.Services.AddSingleton<AdminService>();
        builder.Services.AddScoped<UserSessionRevocationService>();
        builder.Services.AddScoped<UserSearchService>();
        builder.Services.AddScoped<UserDetailsService>();
        builder.Services.AddScoped<UserBadgeBatchService>();
        builder.Services.AddScoped<UserProfileMediaService>();
        builder.Services.AddSingleton<StepUpService>();
        builder.Services.AddSingleton<AuditService>();
        builder.Services.Configure<TelegramSettings>(settings =>
        {
            settings.ParsedAdmins = [new AdminUser(OwnerId, "alice")];
        });
        builder.Services.Configure<AuthSettings>(_ => { });

        _app = builder.Build();
        _app.UseTokenAuth();
        _app.MapUsersEndpoints();

        _adminService = _app.Services.GetRequiredService<AdminService>();
        _adminService.EnsureBootstrapped();
        _tokenService = _app.Services.GetRequiredService<TokenService>();
        _stepUpService = _app.Services.GetRequiredService<StepUpService>();
        _ownerToken = _tokenService.CreateToken(null, null, "owner", "alice", OwnerId);

        _app.StartAsync().GetAwaiter().GetResult();
        _client = _app.GetTestClient();
        _client.DefaultRequestHeaders.Add("Cookie", $"auth_token={_ownerToken}");
    }

    public void Dispose()
    {
        _client.Dispose();
        _app.DisposeAsync().AsTask().GetAwaiter().GetResult();
        try { Directory.Delete(_directory, recursive: true); } catch (IOException) { }
    }

    [Theory]
    [InlineData("POST", "block", StepUpActions.UsersBlock, "BLOCK", AccountRestrictionAction.Block)]
    [InlineData("POST", "unblock", StepUpActions.UsersUnblock, "UNBLOCK", AccountRestrictionAction.Unblock)]
    [InlineData("POST", "deletion", StepUpActions.UsersDeletionSchedule, "SCHEDULE_DELETION", AccountRestrictionAction.ScheduleDeletion)]
    [InlineData("DELETE", "deletion", StepUpActions.UsersDeletionCancel, "CANCEL_DELETION", AccountRestrictionAction.CancelDeletion)]
    public async Task RestrictionRoutes_RequireBoundStepUpAndCallIdentity(
        string method,
        string path,
        string actionKey,
        string actionName,
        AccountRestrictionAction expectedAction)
    {
        const string reason = "Repeated abuse";
        var parameters = $"userId={UserId};action={actionName};reason={reason}";
        var confirmationId = ApproveStepUp(actionKey, parameters);
        using var request = new HttpRequestMessage(new HttpMethod(method), $"/api/users/{UserId}/{path}")
        {
            Content = JsonContent.Create(new { reason })
        };
        request.Headers.Add(RequireStepUpFilter.HeaderName, confirmationId);

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.Equal(UserId, _lastRestrictionRequest?.UserId);
        Assert.Equal(expectedAction, _lastRestrictionRequest?.Action);
        Assert.Equal(reason, _lastRestrictionRequest?.Reason);
        if (expectedAction == AccountRestrictionAction.CancelDeletion)
        {
            using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
            Assert.Equal(AccountStatus.Blocked.ToString(), body.RootElement.GetProperty("accountStatus").GetString());
        }
    }

    [Theory]
    [InlineData("POST", "block")]
    [InlineData("POST", "unblock")]
    [InlineData("POST", "deletion")]
    [InlineData("DELETE", "deletion")]
    public async Task RestrictionRoute_RejectsMissingReasonBeforeCallingIdentity(string method, string path)
    {
        using var request = new HttpRequestMessage(new HttpMethod(method), $"/api/users/{UserId}/{path}")
        {
            Content = JsonContent.Create(new { reason = "   " })
        };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        _identityClient.Verify(client => client.SetAccountRestrictionServerAsync(
            It.IsAny<SetAccountRestrictionServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task RestrictionRoute_RejectsStepUpApprovedForDifferentParameters()
    {
        const string reason = "Repeated abuse";
        var confirmationId = ApproveStepUp(StepUpActions.UsersBlock, $"userId=43;action=BLOCK;reason={reason}");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/block")
        {
            Content = JsonContent.Create(new { reason })
        };
        request.Headers.Add(RequireStepUpFilter.HeaderName, confirmationId);

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.PreconditionRequired, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal($"userId={UserId};action=BLOCK;reason={reason}", body.RootElement.GetProperty("parameters").GetString());
        _identityClient.Verify(client => client.SetAccountRestrictionServerAsync(
            It.IsAny<SetAccountRestrictionServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task RestrictionRoute_RequiresSecurityAdminPermission()
    {
        Assert.True(_adminService.AddAcceptedAdmin(SupportId, "supportuser", "test"));
        Assert.True(_adminService.UpdateRoles(SupportId, [AdminRole.Support], "test"));
        var supportToken = _tokenService.CreateToken(null, null, "support", "supportuser", SupportId);
        using var client = _app.GetTestClient();
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/block")
        {
            Content = JsonContent.Create(new { reason = "Repeated abuse" })
        };
        request.Headers.Add("Cookie", $"auth_token={supportToken}");

        var response = await client.SendAsync(request);

        Assert.Equal(HttpStatusCode.Forbidden, response.StatusCode);
        _identityClient.Verify(client => client.SetAccountRestrictionServerAsync(
            It.IsAny<SetAccountRestrictionServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Theory]
    [InlineData("blocked", AccountStatus.Blocked)]
    [InlineData("pending_deletion", AccountStatus.PendingDeletion)]
    [InlineData("deleted", AccountStatus.Deleted)]
    public async Task Search_FiltersInUsersAndReturnsRestrictionDetails(string status, AccountStatus expectedStatus)
    {
        var response = await _client.GetAsync($"/api/users?query=alice&status={status}&offset=5&size=20");

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.NotNull(_lastSearchRequest);
        Assert.Equal(new[] { expectedStatus }, _lastSearchRequest!.StatusFilters);
        Assert.Equal("alice", _lastSearchRequest.Query);
        Assert.Equal(5, _lastSearchRequest.Offset);
        Assert.Equal(20, _lastSearchRequest.Size);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal(37, body.RootElement.GetProperty("totalCount").GetInt32());
        var user = Assert.Single(body.RootElement.GetProperty("users").EnumerateArray());
        Assert.Equal(expectedStatus.ToString(), user.GetProperty("accountStatus").GetString());
        Assert.Equal("Server policy", user.GetProperty("restrictionReason").GetString());
        Assert.True(user.GetProperty("restrictedAt").ValueKind == JsonValueKind.String);
    }

    [Theory]
    [InlineData("/api/users?query=alice")]
    [InlineData("/api/users?query=alice&status=")]
    [InlineData("/api/users?query=alice&status=all")]
    public async Task Search_AllStatusExcludesDeletedAccounts(string url)
    {
        var response = await _client.GetAsync(url);

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.NotNull(_lastSearchRequest);
        Assert.False(_lastSearchRequest!.HasStatusFilter);
        Assert.Equal(new[] { AccountStatus.Active, AccountStatus.Blocked }, _lastSearchRequest.StatusFilters);
    }

    [Fact]
    public async Task Search_RejectsUnknownStatusWithoutCallingUsers()
    {
        var response = await _client.GetAsync("/api/users?query=alice&status=unknown");

        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        Assert.Null(_lastSearchRequest);
    }

    [Theory]
    [InlineData("bot")]
    [InlineData("lookup-error")]
    public async Task UserRouteGroupFilterReturns404ForBotsAndLookupErrors(string mode)
    {
        if (mode == "bot")
        {
            _usersClient
                .Setup(client => client.GetByIdAsync(It.IsAny<GetByIdRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
                .Returns((GetByIdRequest request, Metadata _, DateTime? __, CancellationToken ___) => UnaryCall(new GetByIdResponse
                {
                    User = new User { Id = request.UserId, IsBot = true }
                }));
        }
        else
        {
            _usersClient
                .Setup(client => client.GetByIdAsync(It.IsAny<GetByIdRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
                .Returns((GetByIdRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                    throw new RpcException(new Status(StatusCode.Unavailable, "Users unavailable")));
        }

        var response = await _client.GetAsync($"/api/users/{UserId}");

        Assert.Equal(HttpStatusCode.NotFound, response.StatusCode);
        _usersClient.Verify(client => client.SearchUsersServerAsync(
            It.IsAny<SearchUsersServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task Search_RequiresUsersReadPermission()
    {
        Assert.True(_adminService.AddAcceptedAdmin(SupportId, "contentuser", "test"));
        Assert.True(_adminService.UpdateRoles(SupportId, [AdminRole.ContentAdmin], "test"));
        var contentToken = _tokenService.CreateToken(null, null, "content", "contentuser", SupportId);
        using var client = _app.GetTestClient();
        client.DefaultRequestHeaders.Add("Cookie", $"auth_token={contentToken}");

        var response = await client.GetAsync("/api/users?query=alice");

        Assert.Equal(HttpStatusCode.Forbidden, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("forbidden", body.RootElement.GetProperty("error").GetString());
        Assert.Equal(AdminPermissions.UsersRead, body.RootElement.GetProperty("permission").GetString());
        Assert.Null(_lastSearchRequest);
    }

    [Fact]
    public async Task GetUserDetails_UsesRawEmailForRestrictedAccount()
    {
        var response = await _client.GetAsync($"/api/users/{UserId}");

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("restricted@example.com", body.RootElement.GetProperty("contacts").GetProperty("email").GetString());
    }

    [Fact]
    public async Task GetUserDetails_ReturnsTheExistingJsonShapeAndAvailableCollections()
    {
        var timestamp = Timestamp.FromDateTime(DateTime.SpecifyKind(DateTime.UtcNow, DateTimeKind.Utc));
        _usersClient
            .Setup(client => client.SearchUsersServerAsync(It.IsAny<SearchUsersServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((SearchUsersServerRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
            {
                var response = CreateSearchResponse(request.StatusFilters.FirstOrDefault(AccountStatus.Blocked));
                response.Results[0].User.Badges.Add(new UserBadge
                {
                    Badge = new Badge
                    {
                        Id = 6,
                        Name = "trusted",
                        Description = "Verified user",
                        ImageUrl = "https://files.example/full",
                        MiniImageUrl = "https://files.example/mini"
                    },
                    Priority = 7,
                    AssignedDate = timestamp,
                    IsPrimary = true
                });
                return UnaryCall(response);
            });
        _usersClient
            .Setup(client => client.GetUserDevicesAsync(It.IsAny<GetUserDevicesRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetUserDevicesRequest request, Metadata _, DateTime? __, CancellationToken ___) => UnaryCall(new GetUserDevicesResponse
            {
                Devices = { new Device
                {
                    DeviceId = "phone-1",
                    OriginalName = "Phone",
                    CustomName = "Personal",
                    OperationSystem = "Android",
                    AppName = "BarkFluff",
                    Location = "Yerevan",
                    AuthorizedAt = timestamp
                } }
            }));
        _usersClient
            .Setup(client => client.GetProfilePosterServerAsync(It.IsAny<GetProfilePosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetProfilePosterServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                UnaryCall(new GetProfilePosterServerResponse { PosterUrl = "https://files.example/poster" }));
        _filesClient
            .Setup(client => client.GetUserStorageInfoServerAsync(It.IsAny<GetUserStorageInfoServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetUserStorageInfoServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                UnaryCall(new GetUserStorageInfoResponse
                {
                    TotalUsedStorage = 123,
                    StorageLimit = 456,
                    StorageByTypes = { new GetUserStorageInfoResponse.Types.StorageByType { FileType = UploadFileType.UserAvatar, UsedStorage = 123 } }
                }));
        _identityClient
            .Setup(client => client.ListOtpVerificationServerAsync(It.IsAny<ListOtpVerificationServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((ListOtpVerificationServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                UnaryCall(new ListOtpVerificationResponse { AuthenticatorEnabled = true, TelegramEnabled = true }));
        _identityClient
            .Setup(client => client.GetActiveSessionsServerAsync(It.IsAny<GetActiveSessionsServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetActiveSessionsServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                UnaryCall(new GetActiveSessionsResponse
                {
                    Sessions = { new GetActiveSessionsResponse.Types.Session
                    {
                        Id = 9,
                        DeviceId = "phone-1",
                        OriginalName = "Phone",
                        CustomName = "Personal",
                        AppName = "BarkFluff",
                        OperationSystem = "Android",
                        Location = "Yerevan",
                        CreatedAt = timestamp,
                        ExpirationAt = timestamp
                    } }
                }));

        var response = await _client.GetAsync($"/api/users/{UserId}");

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal(
            ["profile", "contacts", "devices", "storage", "twoFactor", "sessions", "availability"],
            body.RootElement.EnumerateObject().Select(property => property.Name));

        var profile = body.RootElement.GetProperty("profile");
        Assert.Equal(
            ["id", "firstName", "lastName", "username", "profilePicture", "profilePicturePreview", "profilePosterUrl", "bio", "registrationDate", "storageLimitGb", "accountStatus", "restrictionReason", "restrictedAt", "deletionScheduledAt", "badges"],
            profile.EnumerateObject().Select(property => property.Name));
        Assert.Equal("Alice", profile.GetProperty("firstName").GetString());
        Assert.Equal("https://files.example/poster", profile.GetProperty("profilePosterUrl").GetString());
        Assert.Equal("Blocked", profile.GetProperty("accountStatus").GetString());
        Assert.Equal(JsonValueKind.Null, profile.GetProperty("registrationDate").ValueKind);
        var assignedBadge = profile.GetProperty("badges")[0];
        Assert.Equal(["badge", "priority", "assignedDate", "isPrimary"], assignedBadge.EnumerateObject().Select(property => property.Name));
        Assert.Equal(["id", "name", "description", "imageUrl", "miniImageUrl"], assignedBadge.GetProperty("badge").EnumerateObject().Select(property => property.Name));
        Assert.Equal("https://files.example/mini", assignedBadge.GetProperty("badge").GetProperty("miniImageUrl").GetString());
        Assert.True(assignedBadge.GetProperty("isPrimary").GetBoolean());
        Assert.Equal("restricted@example.com", body.RootElement.GetProperty("contacts").GetProperty("email").GetString());
        var device = body.RootElement.GetProperty("devices")[0];
        Assert.Equal(["deviceId", "originalName", "customName", "operationSystem", "appName", "location", "authorizedAt"], device.EnumerateObject().Select(property => property.Name));
        Assert.Equal("phone-1", device.GetProperty("deviceId").GetString());
        var storage = body.RootElement.GetProperty("storage");
        Assert.Equal(["totalUsedStorage", "storageLimit", "storageByTypes"], storage.EnumerateObject().Select(property => property.Name));
        Assert.Equal(123, storage.GetProperty("totalUsedStorage").GetInt64());
        var storageType = storage.GetProperty("storageByTypes")[0];
        Assert.Equal(["fileType", "fileTypeName", "usedStorage"], storageType.EnumerateObject().Select(property => property.Name));
        Assert.Equal(UploadFileType.UserAvatar.ToString(), storageType.GetProperty("fileTypeName").GetString());
        var twoFactor = body.RootElement.GetProperty("twoFactor");
        Assert.Equal(["authenticatorEnabled", "emailEnabled", "telegramEnabled"], twoFactor.EnumerateObject().Select(property => property.Name));
        Assert.True(twoFactor.GetProperty("authenticatorEnabled").GetBoolean());
        Assert.True(twoFactor.GetProperty("telegramEnabled").GetBoolean());
        var session = body.RootElement.GetProperty("sessions")[0];
        Assert.Equal(["id", "deviceId", "originalName", "customName", "appName", "operationSystem", "location", "createdAt", "expirationAt"], session.EnumerateObject().Select(property => property.Name));
        Assert.Equal(9, session.GetProperty("id").GetInt64());
        var availabilityValues = body.RootElement.GetProperty("availability").EnumerateObject().ToArray();
        Assert.Equal(["contacts", "devices", "storage", "twoFactor", "sessions", "poster"], availabilityValues.Select(property => property.Name));
        foreach (var availability in availabilityValues)
            Assert.True(availability.Value.GetBoolean(), availability.Name);
    }

    [Fact]
    public async Task GetUserDetails_WhenRequiredSearchFailsReturns503()
    {
        _usersClient
            .Setup(client => client.SearchUsersServerAsync(It.IsAny<SearchUsersServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((SearchUsersServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "Users unavailable")));

        var response = await _client.GetAsync($"/api/users/{UserId}");

        Assert.Equal(HttpStatusCode.ServiceUnavailable, response.StatusCode);
    }

    [Fact]
    public async Task GetUserDetails_WhenSearchSucceedsWithoutUserReturns404()
    {
        _usersClient
            .Setup(client => client.SearchUsersServerAsync(It.IsAny<SearchUsersServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((SearchUsersServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(new SearchUsersServerResponse()));

        var response = await _client.GetAsync($"/api/users/{UserId}");

        Assert.Equal(HttpStatusCode.NotFound, response.StatusCode);
    }

    [Fact]
    public async Task GetUserDetails_WhenAuxiliaryServicesFailKeepsNullValuesAndAvailabilityFlags()
    {
        _usersClient
            .Setup(client => client.GetUserContactsAsync(It.IsAny<GetUserContactsRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetUserContactsRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "Contacts unavailable")));
        _usersClient
            .Setup(client => client.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetAccountRestrictionRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "Restriction unavailable")));
        _usersClient
            .Setup(client => client.GetUserDevicesAsync(It.IsAny<GetUserDevicesRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetUserDevicesRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "Devices unavailable")));
        _filesClient
            .Setup(client => client.GetUserStorageInfoServerAsync(It.IsAny<GetUserStorageInfoServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns(UnaryCall(new GetUserStorageInfoResponse { TotalUsedStorage = 128 }));
        _identityClient
            .Setup(client => client.ListOtpVerificationServerAsync(It.IsAny<ListOtpVerificationServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((ListOtpVerificationServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "OTP unavailable")));
        _identityClient
            .Setup(client => client.GetActiveSessionsServerAsync(It.IsAny<GetActiveSessionsServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetActiveSessionsServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "Sessions unavailable")));
        _usersClient
            .Setup(client => client.GetProfilePosterServerAsync(It.IsAny<GetProfilePosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetProfilePosterServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                throw new RpcException(new Status(StatusCode.Unavailable, "Poster unavailable")));

        var response = await _client.GetAsync($"/api/users/{UserId}");

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        foreach (var property in new[] { "contacts", "devices", "twoFactor", "sessions" })
            Assert.Equal(JsonValueKind.Null, body.RootElement.GetProperty(property).ValueKind);
        Assert.Equal(128, body.RootElement.GetProperty("storage").GetProperty("totalUsedStorage").GetInt64());
        Assert.Equal("", body.RootElement.GetProperty("profile").GetProperty("profilePosterUrl").GetString());
        var availability = body.RootElement.GetProperty("availability");
        Assert.False(availability.GetProperty("contacts").GetBoolean());
        Assert.False(availability.GetProperty("devices").GetBoolean());
        Assert.True(availability.GetProperty("storage").GetBoolean());
        Assert.False(availability.GetProperty("twoFactor").GetBoolean());
        Assert.False(availability.GetProperty("sessions").GetBoolean());
        Assert.False(availability.GetProperty("poster").GetBoolean());
    }

    [Fact]
    public async Task AvatarUpload_UpdatesUsersAfterFilesReturns()
    {
        var calls = new List<string>();
        _filesClient
            .Setup(client => client.UploadAvatarServerAsync(It.IsAny<UploadAvatarServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((UploadAvatarServerRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
            {
                calls.Add("files");
                Assert.Equal(UserId, request.UserId);
                Assert.Equal("avatar.png", request.Filename);
                Assert.Equal(new byte[] { 1, 2, 3 }, request.ImageData.ToByteArray());
            })
            .Returns((UploadAvatarServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                UnaryCall(new UploadAvatarServerResponse { FileUrl = "https://files.example/avatar", PreviewUrl = "https://files.example/preview", FileId = "avatar-1" }));
        _usersClient
            .Setup(client => client.SetProfilePictureServerAsync(It.IsAny<SetProfilePictureServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((SetProfilePictureServerRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
            {
                calls.Add("users");
                Assert.Equal(UserId, request.UserId);
                Assert.Equal("https://files.example/avatar", request.ProfilePictureUrl);
                Assert.Equal("https://files.example/preview", request.ProfilePicturePreviewUrl);
            })
            .Returns((SetProfilePictureServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(new SetProfilePictureServerResponse()));
        using var content = new MultipartFormDataContent();
        content.Add(new ByteArrayContent([1, 2, 3]), "avatar", "avatar.png");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/avatar") { Content = content };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.Equal(["files", "users"], calls);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("https://files.example/avatar", body.RootElement.GetProperty("fileUrl").GetString());
        Assert.Equal("https://files.example/preview", body.RootElement.GetProperty("previewUrl").GetString());
        Assert.Equal("avatar-1", body.RootElement.GetProperty("fileId").GetString());
    }

    [Fact]
    public async Task PosterUpload_UpdatesUsersAfterFilesReturns()
    {
        var calls = new List<string>();
        _filesClient
            .Setup(client => client.UploadPosterServerAsync(It.IsAny<UploadPosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((UploadPosterServerRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
            {
                calls.Add("files");
                Assert.Equal(UserId, request.UserId);
                Assert.Equal("poster.png", request.Filename);
                Assert.Equal(new byte[] { 4, 5, 6 }, request.ImageData.ToByteArray());
            })
            .Returns((UploadPosterServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) =>
                UnaryCall(new UploadPosterServerResponse { FileUrl = "https://files.example/poster", FileId = "poster-1" }));
        _usersClient
            .Setup(client => client.SetProfilePosterServerAsync(It.IsAny<SetProfilePosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((SetProfilePosterServerRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
            {
                calls.Add("users");
                Assert.Equal(UserId, request.UserId);
                Assert.Equal("poster-1", request.PosterFileId);
            })
            .Returns((SetProfilePosterServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(new SetProfilePosterServerResponse()));
        using var content = new MultipartFormDataContent();
        content.Add(new ByteArrayContent([4, 5, 6]), "poster", "poster.png");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/poster") { Content = content };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.Equal(["files", "users"], calls);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("https://files.example/poster", body.RootElement.GetProperty("posterUrl").GetString());
        Assert.Equal("poster-1", body.RootElement.GetProperty("fileId").GetString());
    }

    [Theory]
    [InlineData("avatar")]
    [InlineData("poster")]
    public async Task ProfileMediaUpload_RejectsNonMultipartRequests(string mediaType)
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/{mediaType}")
        {
            Content = new StringContent("{}", System.Text.Encoding.UTF8, "application/json")
        };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("Expected multipart/form-data", body.RootElement.GetString());
        _filesClient.Verify(client => client.UploadAvatarServerAsync(
            It.IsAny<UploadAvatarServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
        _filesClient.Verify(client => client.UploadPosterServerAsync(
            It.IsAny<UploadPosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task AvatarUpload_RejectsMissingFile()
    {
        using var content = new MultipartFormDataContent();
        content.Add(new StringContent("unused"), "other");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/avatar") { Content = content };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("No avatar file provided", body.RootElement.GetString());
        _filesClient.Verify(client => client.UploadAvatarServerAsync(
            It.IsAny<UploadAvatarServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Fact]
    public async Task PosterUpload_RejectsFilesOverFifteenMegabytes()
    {
        using var content = new MultipartFormDataContent();
        content.Add(new ByteArrayContent(new byte[15 * 1024 * 1024 + 1]), "poster", "poster.png");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/poster") { Content = content };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        Assert.Equal("File too large (max 15 MB)", body.RootElement.GetString());
        _filesClient.Verify(client => client.UploadPosterServerAsync(
            It.IsAny<UploadPosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    private void ConfigureClients()
    {
        _usersClient
            .Setup(client => client.GetByIdAsync(It.IsAny<GetByIdRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetByIdRequest request, Metadata _, DateTime? __, CancellationToken ___) => UnaryCall(new GetByIdResponse
            {
                User = new User { Id = request.UserId }
            }));

        _usersClient
            .Setup(client => client.SearchUsersServerAsync(It.IsAny<SearchUsersServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((SearchUsersServerRequest request, Metadata _, DateTime? __, CancellationToken ___) => _lastSearchRequest = request)
            .Returns((SearchUsersServerRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
                UnaryCall(CreateSearchResponse(request.StatusFilters.FirstOrDefault(AccountStatus.Blocked))));

        _usersClient
            .Setup(client => client.GetUserContactsAsync(It.IsAny<GetUserContactsRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetUserContactsRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
                UnaryCall(new GetUserContactsResponse { User = new User { Id = request.UserId }, Contact = new UserContact() }));

        _usersClient
            .Setup(client => client.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((GetAccountRestrictionRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
                UnaryCall(new GetAccountRestrictionResponse
                {
                    Email = request.UserId == UserId ? "restricted@example.com" : string.Empty,
                    Restriction = CreateRestriction()
                }));

        _identityClient
            .Setup(client => client.SetAccountRestrictionServerAsync(It.IsAny<SetAccountRestrictionServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((SetAccountRestrictionServerRequest request, Metadata _, DateTime? __, CancellationToken ___) => _lastRestrictionRequest = request)
            .Returns((SetAccountRestrictionServerRequest request, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(new SetAccountRestrictionServerResponse
            {
                Restriction = CreateRestriction(request.Action switch
                {
                    AccountRestrictionAction.Unblock => AccountStatus.Active,
                    AccountRestrictionAction.ScheduleDeletion => AccountStatus.PendingDeletion,
                    AccountRestrictionAction.CancelDeletion => AccountStatus.Blocked,
                    _ => AccountStatus.Blocked
                })
            }));
    }

    [Fact]
    public async Task BadgeBatch_AppliesAllChangesUnderOneStepUpAndReportsFailures()
    {
        var calls = new List<string>();
        _usersClient
            .Setup(client => client.RemoveUserBadgeAsync(It.IsAny<RemoveUserBadgeRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((RemoveUserBadgeRequest request, Metadata _, DateTime? __, CancellationToken ___) => calls.Add($"remove:{request.BadgeId}"))
            .Returns((RemoveUserBadgeRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
                UnaryCall(new RemoveUserBadgeResponse { Success = request.BadgeId != 8 }));
        _usersClient
            .Setup(client => client.AssignUserBadgeAsync(It.IsAny<AssignUserBadgeRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Returns((AssignUserBadgeRequest request, Metadata _, DateTime? __, CancellationToken ___) =>
            {
                calls.Add($"add:{request.BadgeId}");
                if (request.BadgeId == 7)
                    throw new RpcException(new Status(StatusCode.AlreadyExists, "Бейдж уже назначен"));
                return UnaryCall(new AssignUserBadgeResponse
                {
                    UserBadge = new UserBadge { Badge = new Badge { Id = request.BadgeId, Name = $"b{request.BadgeId}" }, Priority = request.Priority }
                });
            });
        // Step-up is bound to the normalized set, independent of selection order and duplicates.
        var confirmationId = ApproveStepUp(StepUpActions.UserBadgesUpdate, $"userId={UserId};add=3,7;remove=8,9");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/badges/batch")
        {
            Content = JsonContent.Create(new { add = new[] { 7, 3, 3 }, remove = new[] { 9, 8 } })
        };
        request.Headers.Add(RequireStepUpFilter.HeaderName, confirmationId);

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.Equal(["remove:8", "remove:9", "add:3", "add:7"], calls);
        using var body = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        var addedBadge = body.RootElement.GetProperty("added").EnumerateArray().Single();
        Assert.Equal(["badge", "priority", "assignedDate", "isPrimary"], addedBadge.EnumerateObject().Select(property => property.Name));
        Assert.Equal(3, addedBadge.GetProperty("badge").GetProperty("id").GetInt32());
        Assert.Equal("", addedBadge.GetProperty("badge").GetProperty("miniImageUrl").GetString());
        Assert.Equal(JsonValueKind.Null, addedBadge.GetProperty("assignedDate").ValueKind);
        Assert.False(addedBadge.GetProperty("isPrimary").GetBoolean());
        Assert.Equal(9, body.RootElement.GetProperty("removed").EnumerateArray().Single().GetInt32());
        var failures = body.RootElement.GetProperty("failed").EnumerateArray().ToArray();
        Assert.Equal(2, failures.Length);
        Assert.Equal("remove", failures[0].GetProperty("operation").GetString());
        Assert.Equal(8, failures[0].GetProperty("badgeId").GetInt32());
        Assert.Equal("Бейдж не снят", failures[0].GetProperty("message").GetString());
        var failure = failures[1];
        Assert.Equal(7, failure.GetProperty("badgeId").GetInt32());
        Assert.Equal("add", failure.GetProperty("operation").GetString());
        Assert.Equal("Бейдж уже назначен", failure.GetProperty("message").GetString());
    }

    [Fact]
    public async Task BadgeBatch_RejectsStepUpApprovedForDifferentSet()
    {
        var confirmationId = ApproveStepUp(StepUpActions.UserBadgesUpdate, $"userId={UserId};add=3;remove=");
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/badges/batch")
        {
            Content = JsonContent.Create(new { add = new[] { 3, 4 } })
        };
        request.Headers.Add(RequireStepUpFilter.HeaderName, confirmationId);

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.PreconditionRequired, response.StatusCode);
        _usersClient.Verify(client => client.AssignUserBadgeAsync(
            It.IsAny<AssignUserBadgeRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()), Times.Never);
    }

    [Theory]
    [InlineData("{}")]
    [InlineData("{\"add\":[5],\"remove\":[5]}")]
    [InlineData("{\"add\":[0]}")]
    public async Task BadgeBatch_RejectsInvalidChangesBeforeStepUp(string json)
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, $"/api/users/{UserId}/badges/batch")
        {
            Content = new StringContent(json, System.Text.Encoding.UTF8, "application/json")
        };

        var response = await _client.SendAsync(request);

        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
    }

    private static SearchUsersServerResponse CreateSearchResponse(AccountStatus status)
    {
        var user = new User
        {
            Id = UserId,
            FirstName = "Alice",
            Username = "alice",
            AccountStatus = status
        };
        return new SearchUsersServerResponse
        {
            TotalCount = 37,
            Users = { user },
            Results =
            {
                new SearchUserServerResult { User = user, Restriction = CreateRestriction(status) }
            }
        };
    }

    private static AccountRestrictionInfo CreateRestriction(AccountStatus status = AccountStatus.Blocked) => new()
    {
        Status = status,
        Reason = "Server policy",
        RestrictedAt = Timestamp.FromDateTime(DateTime.SpecifyKind(DateTime.UtcNow, DateTimeKind.Utc)),
        DeletionScheduledAt = Timestamp.FromDateTime(DateTime.SpecifyKind(DateTime.UtcNow.AddDays(7), DateTimeKind.Utc))
    };

    private string ApproveStepUp(string actionKey, string parameters)
    {
        var request = _stepUpService.CreateRequest(new PendingStepUp
        {
            ActionKey = actionKey,
            Params = parameters,
            TokenId = _ownerToken,
            TargetTelegramUserId = OwnerId
        });
        Assert.True(_stepUpService.Resolve(request.ConfirmationId, StepUpStatus.Approved, OwnerId));
        return request.ConfirmationId;
    }

    private static AsyncUnaryCall<T> UnaryCall<T>(T response)
    {
        return new AsyncUnaryCall<T>(
            Task.FromResult(response),
            Task.FromResult(new Metadata()),
            () => new Status(StatusCode.OK, string.Empty),
            () => new Metadata(),
            () => { });
    }
}
