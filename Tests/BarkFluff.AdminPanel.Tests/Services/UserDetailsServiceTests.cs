using Barkfluff.AdminPanel.Services;

using BarkFluff.Proto.Files;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;

using Grpc.Core;

using Moq;

using Xunit;

namespace Barkfluff.AdminPanel.Tests.Services;

public sealed class UserDetailsServiceTests
{
    [Fact]
    public async Task GetDetailsAsync_StartsAllEightIndependentCallsBeforeWaitingForResults()
    {
        var usersClient = new Mock<UsersServerApi.UsersServerApiClient>();
        var filesClient = new Mock<FilesServerApi.FilesServerApiClient>();
        var identityClient = new Mock<IdentityServerApi.IdentityServerApiClient>();
        var allStarted = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var startedCount = 0;
        void MarkStarted()
        {
            if (Interlocked.Increment(ref startedCount) == 8)
                allStarted.TrySetResult();
        }

        var userSearch = new TaskCompletionSource<SearchUsersServerResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var contacts = new TaskCompletionSource<GetUserContactsResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var restriction = new TaskCompletionSource<GetAccountRestrictionResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var devices = new TaskCompletionSource<GetUserDevicesResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var storage = new TaskCompletionSource<GetUserStorageInfoResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var twoFactor = new TaskCompletionSource<ListOtpVerificationResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var sessions = new TaskCompletionSource<GetActiveSessionsResponse>(TaskCreationOptions.RunContinuationsAsynchronously);
        var poster = new TaskCompletionSource<GetProfilePosterServerResponse>(TaskCreationOptions.RunContinuationsAsynchronously);

        usersClient
            .Setup(client => client.SearchUsersServerAsync(It.IsAny<SearchUsersServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((SearchUsersServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((SearchUsersServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(userSearch.Task));
        usersClient
            .Setup(client => client.GetUserContactsAsync(It.IsAny<GetUserContactsRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((GetUserContactsRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((GetUserContactsRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(contacts.Task));
        usersClient
            .Setup(client => client.GetAccountRestrictionAsync(It.IsAny<GetAccountRestrictionRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((GetAccountRestrictionRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((GetAccountRestrictionRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(restriction.Task));
        usersClient
            .Setup(client => client.GetUserDevicesAsync(It.IsAny<GetUserDevicesRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((GetUserDevicesRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((GetUserDevicesRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(devices.Task));
        usersClient
            .Setup(client => client.GetProfilePosterServerAsync(It.IsAny<GetProfilePosterServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((GetProfilePosterServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((GetProfilePosterServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(poster.Task));
        filesClient
            .Setup(client => client.GetUserStorageInfoServerAsync(It.IsAny<GetUserStorageInfoServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((GetUserStorageInfoServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((GetUserStorageInfoServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(storage.Task));
        identityClient
            .Setup(client => client.ListOtpVerificationServerAsync(It.IsAny<ListOtpVerificationServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((ListOtpVerificationServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((ListOtpVerificationServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(twoFactor.Task));
        identityClient
            .Setup(client => client.GetActiveSessionsServerAsync(It.IsAny<GetActiveSessionsServerRequest>(), It.IsAny<Metadata>(), It.IsAny<DateTime?>(), It.IsAny<CancellationToken>()))
            .Callback((GetActiveSessionsServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => MarkStarted())
            .Returns((GetActiveSessionsServerRequest _, Metadata __, DateTime? ___, CancellationToken ____) => UnaryCall(sessions.Task));

        var service = new UserDetailsService(usersClient.Object, filesClient.Object, identityClient.Object);
        var resultTask = service.GetDetailsAsync(42);

        await allStarted.Task.WaitAsync(TimeSpan.FromSeconds(5));
        userSearch.SetResult(new SearchUsersServerResponse { Users = { new User { Id = 42 } } });
        contacts.SetResult(new GetUserContactsResponse());
        restriction.SetResult(new GetAccountRestrictionResponse());
        devices.SetResult(new GetUserDevicesResponse());
        storage.SetResult(new GetUserStorageInfoResponse());
        twoFactor.SetResult(new ListOtpVerificationResponse());
        sessions.SetResult(new GetActiveSessionsResponse());
        poster.SetResult(new GetProfilePosterServerResponse());

        var result = await resultTask;

        Assert.True(result.UserSearchAvailable);
        Assert.Equal(42, result.User?.Id);
        Assert.Equal(8, startedCount);
        Assert.True(result.ContactsAvailable);
        Assert.True(result.DevicesAvailable);
        Assert.True(result.StorageAvailable);
        Assert.True(result.TwoFactorAvailable);
        Assert.True(result.SessionsAvailable);
        Assert.True(result.PosterAvailable);
    }

    private static AsyncUnaryCall<T> UnaryCall<T>(Task<T> response) => new(
        response,
        Task.FromResult(new Metadata()),
        () => Status.DefaultSuccess,
        () => new Metadata(),
        () => { });
}
