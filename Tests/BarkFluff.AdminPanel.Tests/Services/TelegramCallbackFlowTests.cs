using Barkfluff.AdminPanel.Data;
using Barkfluff.AdminPanel.Models;
using Barkfluff.AdminPanel.Services;

using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;

using System.Net;
using System.Text;
using System.Text.Json;

using Telegram.Bot;
using Telegram.Bot.Types;
using Telegram.Bot.Types.Enums;

using Xunit;

namespace Barkfluff.AdminPanel.Tests.Services;

[Collection("LiteDb")]
public sealed class TelegramCallbackFlowTests : IDisposable
{
    private const long OwnerId = 100;

    private readonly string _directory = Path.Combine(Path.GetTempPath(), $"adminpanel-telegram-callbacks-{Guid.NewGuid():N}");
    private readonly TokenDbContext _db;
    private readonly AuditDbContext _auditDb;
    private readonly AuditService _auditService;
    private readonly AdminService _adminService;
    private readonly PendingAuthService _pendingAuthService;
    private readonly StepUpService _stepUpService;
    private readonly TokenService _tokenService;
    private readonly TelegramApiHandler _apiHandler = new();
    private readonly HttpClient _httpClient;
    private readonly ITelegramBotClient _botClient;
    private readonly UpdateHandler _handler;

    public TelegramCallbackFlowTests()
    {
        Directory.CreateDirectory(_directory);
        var authSettings = Options.Create(new AuthSettings());
        _db = new TokenDbContext(Options.Create(new LiteDbSettings
        {
            Path = Path.Combine(_directory, "tokens.db")
        }));
        _auditDb = new AuditDbContext(Options.Create(new AuditDbSettings
        {
            Path = Path.Combine(_directory, "audit.db")
        }));
        _auditService = new AuditService(_auditDb, NullLogger<AuditService>.Instance);
        _adminService = new AdminService(
            _db,
            Options.Create(new TelegramSettings { ParsedAdmins = [new AdminUser(OwnerId, "alice")] }),
            NullLogger<AdminService>.Instance);
        _adminService.EnsureBootstrapped();
        _pendingAuthService = new PendingAuthService(authSettings);
        _stepUpService = new StepUpService();
        _tokenService = new TokenService(_db, authSettings);
        _httpClient = new HttpClient(_apiHandler);
        _botClient = new TelegramBotClient("123:TEST", _httpClient);
        _handler = new UpdateHandler(
            _botClient,
            _pendingAuthService,
            _tokenService,
            _adminService,
            new AdminInvitationService(_db, _adminService, NullLogger<AdminInvitationService>.Instance),
            _stepUpService,
            _auditService,
            authSettings,
            NullLogger.Instance);
    }

    public void Dispose()
    {
        _stepUpService.Dispose();
        _httpClient.Dispose();
        _auditDb.Dispose();
        _db.Dispose();
        try { Directory.Delete(_directory, recursive: true); } catch (IOException) { }
    }

    [Theory]
    [InlineData("approve", StepUpStatus.Approved, "approved", "Подтверждено!")]
    [InlineData("reject", StepUpStatus.Rejected, "rejected", "Отклонено.")]
    public async Task StepUpCallback_TargetAdminResolvesAndAudits(string action, StepUpStatus expectedStatus, string expectedOutcome, string expectedAnswer)
    {
        var request = CreateStepUpRequest(OwnerId);

        await HandleCallbackAsync(OwnerId, $"stepup:{request.ConfirmationId}:{action}");

        Assert.Equal(expectedStatus, _stepUpService.GetRequest(request.ConfirmationId)!.Status);
        var audit = Assert.Single(_auditService.GetEntries(10, null));
        Assert.Equal(StepUpActions.UsersBlock, audit.Action);
        Assert.Equal(expectedOutcome, audit.Outcome);
        Assert.Equal(request.ConfirmationId, audit.ConfirmationId);
        Assert.Equal(expectedAnswer, GetCallbackAnswer());
        Assert.Contains(_apiHandler.Requests, item => item.Method == "editMessageText");
    }

    [Fact]
    public async Task StepUpCallback_ActiveAdminOtherThanTargetCannotResolve()
    {
        Assert.True(_adminService.AddAcceptedAdmin(200, "bobuser", "alice"));
        var request = CreateStepUpRequest(200);

        await HandleCallbackAsync(OwnerId, $"stepup:{request.ConfirmationId}:approve");

        Assert.Equal(StepUpStatus.Pending, _stepUpService.GetRequest(request.ConfirmationId)!.Status);
        Assert.Empty(_auditService.GetEntries(10, null));
        Assert.Equal("Это подтверждение адресовано другому администратору.", GetCallbackAnswer());
        Assert.DoesNotContain(_apiHandler.Requests, item => item.Method == "editMessageText");
    }

    [Fact]
    public async Task StepUpCallback_NonAdminIsRejectedBeforeTargetResolution()
    {
        var request = CreateStepUpRequest(OwnerId);

        await HandleCallbackAsync(201, $"stepup:{request.ConfirmationId}:approve");

        Assert.Equal(StepUpStatus.Pending, _stepUpService.GetRequest(request.ConfirmationId)!.Status);
        Assert.Empty(_auditService.GetEntries(10, null));
        Assert.Equal("You are not authorized to perform this action.", GetCallbackAnswer());
        Assert.DoesNotContain(_apiHandler.Requests, item => item.Method == "editMessageText");
    }

    [Fact]
    public async Task StepUpCallback_ExpiredRequestCannotBeResolved()
    {
        var request = CreateStepUpRequest(OwnerId, DateTime.UtcNow.AddMinutes(-6));

        await HandleCallbackAsync(OwnerId, $"stepup:{request.ConfirmationId}:approve");

        Assert.Equal(StepUpStatus.Expired, _stepUpService.GetRequest(request.ConfirmationId)!.Status);
        Assert.Empty(_auditService.GetEntries(10, null));
        Assert.Equal("Подтверждение устарело или уже обработано.", GetCallbackAnswer());
        Assert.DoesNotContain(_apiHandler.Requests, item => item.Method == "editMessageText");
    }

    [Fact]
    public async Task StepUpCallback_RepeatedResolutionIsIdempotent()
    {
        var request = CreateStepUpRequest(OwnerId);

        await HandleCallbackAsync(OwnerId, $"stepup:{request.ConfirmationId}:approve");
        await HandleCallbackAsync(OwnerId, $"stepup:{request.ConfirmationId}:approve");

        Assert.Equal(StepUpStatus.Approved, _stepUpService.GetRequest(request.ConfirmationId)!.Status);
        var audit = Assert.Single(_auditService.GetEntries(10, null));
        Assert.Equal("approved", audit.Outcome);
        Assert.Equal(1, _apiHandler.Requests.Count(item => item.Method == "editMessageText"));
        Assert.Equal("Подтверждение устарело или уже обработано.", GetCallbackAnswer(1));
    }

    [Fact]
    public async Task StepUpCallback_EditFailureStillAuditsAndAnswers()
    {
        var request = CreateStepUpRequest(OwnerId);
        _apiHandler.FailEditMessageText = true;

        await HandleCallbackAsync(OwnerId, $"stepup:{request.ConfirmationId}:approve");

        Assert.Equal(StepUpStatus.Approved, _stepUpService.GetRequest(request.ConfirmationId)!.Status);
        Assert.Equal("approved", Assert.Single(_auditService.GetEntries(10, null)).Outcome);
        Assert.Equal("Подтверждено!", GetCallbackAnswer());
        Assert.Contains(_apiHandler.Requests, item => item.Method == "editMessageText");
    }

    [Theory]
    [InlineData("approve", AuthRequestStatus.Approved, "auth.login.approve")]
    [InlineData("reject", AuthRequestStatus.Rejected, "auth.login.reject")]
    public async Task LoginCallback_RemainsAvailableToActiveAdmin(string action, AuthRequestStatus expectedStatus, string expectedAuditAction)
    {
        var request = _pendingAuthService.CreateRequest("192.0.2.1", "Firefox", "Linux", "UA", "Browser", "alice", OwnerId);

        await HandleCallbackAsync(OwnerId, $"auth:{request.RequestId}:{action}");

        Assert.Equal(expectedStatus, _pendingAuthService.GetRequest(request.RequestId)!.Status);
        var audit = Assert.Single(_auditService.GetEntries(10, null));
        Assert.Equal(expectedAuditAction, audit.Action);
        Assert.Equal("ok", audit.Outcome);
        if (expectedStatus == AuthRequestStatus.Approved)
        {
            Assert.NotNull(request.TokenId);
            Assert.Equal(OwnerId, _tokenService.GetToken(request.TokenId!.Value)!.ApprovedByTelegramUserId);
        }
        else
        {
            Assert.Null(request.TokenId);
        }
    }

    [Theory]
    [InlineData("view")]
    [InlineData("revoke")]
    public async Task SessionCallback_OtherAdminsSessionCannotBeViewedOrRevoked(string action)
    {
        var sessionId = _tokenService.CreateToken("192.0.2.2", "UA", "Bob session", "bobuser", 200);

        await HandleCallbackAsync(OwnerId, $"session:{action}:{sessionId}");

        Assert.NotNull(_tokenService.GetToken(sessionId));
        Assert.Equal("Сессия не найдена или вам не принадлежит.", GetCallbackAnswer());
        Assert.DoesNotContain(_apiHandler.Requests, item => item.Method == "editMessageText");
    }

    [Fact]
    public async Task SessionCallback_OwnerCanViewAndRevokeOwnSession()
    {
        var sessionId = _tokenService.CreateToken("192.0.2.3", "UA", "Alice session", "alice", OwnerId);

        await HandleCallbackAsync(OwnerId, "menu:home");
        await FollowCallbackAsync("menu:sessions");
        await FollowCallbackAsync("session:list:0");
        await FollowCallbackAsync($"session:view:{sessionId}");

        var view = _apiHandler.Requests.Last(item => item.Method == "editMessageText");
        Assert.Contains("Alice session", view.Body);

        await FollowCallbackAsync($"session:confirm:{sessionId}");
        Assert.NotNull(_tokenService.GetToken(sessionId));

        await FollowCallbackAsync($"session:revoke:{sessionId}");
        Assert.Null(_tokenService.GetToken(sessionId));
        Assert.Equal("Сессия завершена.", GetCallbackAnswer(5));

        await FollowCallbackAsync("session:list:0");
        var sessions = _apiHandler.Requests.Last(item => item.Method == "editMessageText");
        using var sessionsBody = JsonDocument.Parse(sessions.Body);
        Assert.Contains("Активных сессий нет.", sessionsBody.RootElement.GetProperty("text").GetString());

        async Task FollowCallbackAsync(string expectedData)
        {
            var edit = _apiHandler.Requests.Last(item => item.Method == "editMessageText");
            using var body = JsonDocument.Parse(edit.Body);
            var callbackData = body.RootElement.GetProperty("reply_markup").GetProperty("inline_keyboard")
                .EnumerateArray()
                .SelectMany(row => row.EnumerateArray())
                .Select(button => button.GetProperty("callback_data").GetString());
            var emittedData = Assert.Single(callbackData, data => data == expectedData);
            await HandleCallbackAsync(OwnerId, emittedData!);
        }
    }

    private PendingStepUp CreateStepUpRequest(long targetTelegramUserId, DateTime? createdAt = null)
    {
        var request = new PendingStepUp
        {
            ActionKey = StepUpActions.UsersBlock,
            Params = "userId=42;reason=policy",
            TokenId = Guid.NewGuid(),
            TargetTelegramUserId = targetTelegramUserId,
            IpAddress = "192.0.2.10",
            CreatedAt = createdAt ?? DateTime.UtcNow
        };
        return _stepUpService.CreateRequest(request);
    }

    private async Task HandleCallbackAsync(long userId, string data)
    {
        await _handler.HandleUpdateAsync(_botClient, CreateCallbackUpdate(userId, data), CancellationToken.None);
    }

    private string? GetCallbackAnswer(int index = 0)
    {
        var request = _apiHandler.Requests.Where(item => item.Method == "answerCallbackQuery").ElementAt(index);
        using var body = JsonDocument.Parse(request.Body);
        return body.RootElement.GetProperty("text").GetString();
    }

    private static Update CreateCallbackUpdate(long userId, string data)
    {
        return new Update
        {
            Id = 1,
            CallbackQuery = new CallbackQuery
            {
                Id = "callback-1",
                From = new User { Id = userId, Username = "testuser", FirstName = "Test" },
                Data = data,
                Message = new Message
                {
                    Id = 10,
                    Chat = new Chat { Id = userId, Type = ChatType.Private },
                    From = new User { Id = 999, IsBot = true, Username = "barkbot", FirstName = "Bark" },
                    Text = "callback"
                }
            }
        };
    }

    private sealed class TelegramApiHandler : HttpMessageHandler
    {
        public List<ApiRequest> Requests { get; } = new();
        public bool FailEditMessageText { get; set; }

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var body = request.Content == null
                ? string.Empty
                : await request.Content.ReadAsStringAsync(cancellationToken);
            var method = request.RequestUri?.AbsolutePath.Split('/').Last() ?? string.Empty;
            Requests.Add(new ApiRequest(method, body));

            if (method == "editMessageText" && FailEditMessageText)
            {
                return new HttpResponseMessage(HttpStatusCode.BadRequest)
                {
                    Content = new StringContent("{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: edit failed\"}", Encoding.UTF8, "application/json")
                };
            }

            var responseBody = method == "answerCallbackQuery"
                ? "{\"ok\":true,\"result\":true}"
                : "{\"ok\":true,\"result\":{\"message_id\":42,\"chat\":{\"id\":100,\"type\":\"private\"},\"date\":1700000000,\"text\":\"ok\"}}";
            return new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(responseBody, Encoding.UTF8, "application/json")
            };
        }
    }

    private sealed record ApiRequest(string Method, string Body);
}
