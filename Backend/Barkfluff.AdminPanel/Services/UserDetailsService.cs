using BarkFluff.Proto.Files;
using BarkFluff.Proto.Identity;
using BarkFluff.Proto.Users;

namespace Barkfluff.AdminPanel.Services;

public sealed record UserDetailsData(
    bool UserSearchAvailable,
    User? User,
    AccountRestrictionInfo? UserRestriction,
    GetUserContactsResponse? Contacts,
    bool ContactsAvailable,
    GetAccountRestrictionResponse? Restriction,
    GetUserDevicesResponse? Devices,
    bool DevicesAvailable,
    GetUserStorageInfoResponse? Storage,
    bool StorageAvailable,
    ListOtpVerificationResponse? TwoFactor,
    bool TwoFactorAvailable,
    GetActiveSessionsResponse? Sessions,
    bool SessionsAvailable,
    GetProfilePosterServerResponse? Poster,
    bool PosterAvailable);

public sealed class UserDetailsService(
    UsersServerApi.UsersServerApiClient usersClient,
    FilesServerApi.FilesServerApiClient filesClient,
    IdentityServerApi.IdentityServerApiClient identityClient)
{
    public async Task<UserDetailsData> GetDetailsAsync(long userId)
    {
        // Keep all eight independent lookups in flight together. SearchUsersServer includes badges,
        // while the auxiliary calls retain their independent availability in the response.
        var userSearchTask = SafeCall(() => usersClient.SearchUsersServerAsync(new SearchUsersServerRequest
        {
            Query = userId.ToString(),
            Offset = 0,
            Size = 1
        }));
        var contactsTask = SafeCall(() => usersClient.GetUserContactsAsync(new GetUserContactsRequest { UserId = userId }));
        var restrictionTask = SafeCall(() => usersClient.GetAccountRestrictionAsync(new GetAccountRestrictionRequest { UserId = userId }));
        var devicesTask = SafeCall(() => usersClient.GetUserDevicesAsync(new GetUserDevicesRequest { UserId = userId }));
        var storageTask = SafeCall(() => filesClient.GetUserStorageInfoServerAsync(new GetUserStorageInfoServerRequest { UserId = userId }));
        var twoFactorTask = SafeCall(() => identityClient.ListOtpVerificationServerAsync(new ListOtpVerificationServerRequest { UserId = userId }));
        var sessionsTask = SafeCall(() => identityClient.GetActiveSessionsServerAsync(new GetActiveSessionsServerRequest { UserId = userId }));
        var posterTask = SafeCall(() => usersClient.GetProfilePosterServerAsync(new GetProfilePosterServerRequest { UserId = userId }));

        await Task.WhenAll(userSearchTask, contactsTask, restrictionTask, devicesTask, storageTask, twoFactorTask, sessionsTask, posterTask);

        var userSearch = userSearchTask.Result;
        var firstResult = userSearch.Value?.Results.FirstOrDefault();

        return new UserDetailsData(
            userSearch.Available,
            firstResult?.User ?? userSearch.Value?.Users.FirstOrDefault(),
            firstResult?.Restriction,
            contactsTask.Result.Value,
            contactsTask.Result.Available,
            restrictionTask.Result.Value,
            devicesTask.Result.Value,
            devicesTask.Result.Available,
            storageTask.Result.Value,
            storageTask.Result.Available,
            twoFactorTask.Result.Value,
            twoFactorTask.Result.Available,
            sessionsTask.Result.Value,
            sessionsTask.Result.Available,
            posterTask.Result.Value,
            posterTask.Result.Available);
    }

    private static async Task<GrpcCallResult<T>> SafeCall<T>(Func<Grpc.Core.AsyncUnaryCall<T>> call) where T : class
    {
        try
        {
            return new GrpcCallResult<T>(await call(), true);
        }
        catch
        {
            return new GrpcCallResult<T>(null, false);
        }
    }

    private sealed record GrpcCallResult<T>(T? Value, bool Available) where T : class;
}
