using BarkFluff.Proto.Users;
using BarkFluff.Users.Infrastructure;
using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.AccountRestrictions;

public sealed class ClaimAccountsForDeletionCommandHandler : IRequestHandler<ClaimAccountsForDeletionCommand, ClaimAccountsForDeletionResponse>
{
    private readonly AccountDeletionStorage _accountDeletionStorage;
    private readonly UserInfoQueueSender _userInfoQueueSender;

    public ClaimAccountsForDeletionCommandHandler(AccountDeletionStorage accountDeletionStorage, UserInfoQueueSender userInfoQueueSender)
    {
        _accountDeletionStorage = accountDeletionStorage;
        _userInfoQueueSender = userInfoQueueSender;
    }

    public async Task<ClaimAccountsForDeletionResponse> Handle(ClaimAccountsForDeletionCommand request, CancellationToken cancellationToken)
    {
        var userIds = await _accountDeletionStorage.ClaimAccountsForDeletion(request.Limit, cancellationToken);
        foreach (var userId in userIds)
        {
            await _userInfoQueueSender.NameChangedEvent(userId, "Удалённый пользователь", string.Empty);
            await _userInfoQueueSender.UserChangedAvatarEvent(userId, string.Empty, string.Empty);
        }

        var response = new ClaimAccountsForDeletionResponse();
        response.UserIds.AddRange(userIds);
        return response;
    }
}
