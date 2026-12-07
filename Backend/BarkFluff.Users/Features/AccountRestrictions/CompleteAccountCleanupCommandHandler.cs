using BarkFluff.Users.Persistence.Services;

using MediatR;

namespace BarkFluff.Users.Features.AccountRestrictions;

public sealed class CompleteAccountCleanupCommandHandler : IRequestHandler<CompleteAccountCleanupCommand>
{
    private readonly AccountDeletionStorage _accountDeletionStorage;

    public CompleteAccountCleanupCommandHandler(AccountDeletionStorage accountDeletionStorage) => _accountDeletionStorage = accountDeletionStorage;

    public Task Handle(CompleteAccountCleanupCommand request, CancellationToken cancellationToken) =>
        _accountDeletionStorage.CompleteAccountCleanup(request.UserId, cancellationToken);
}
