using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;

using Grpc.Core;

using MediatR;

namespace BarkFluff.Messages.Features.GetChat;

public sealed class GetChatQueryHandler(
    UserContext userContext,
    ChatsStorage chatsStorage,
    ChatDraftsStorage draftsStorage,
    UsersServerApi.UsersServerApiClient usersClient,
    FilesServerApi.FilesServerApiClient filesClient,
    ChatListStateService chatListState)
    : IRequestHandler<GetChatQuery, Chat>
{
    public async Task<Chat> Handle(GetChatQuery request, CancellationToken cancellationToken)
    {
        if (!Guid.TryParse(request.ChatId, out var chatId))
            throw UnavailableChat();

        var chat = await chatsStorage.GetVisibleUserChat(userContext.UserId, chatId, cancellationToken);
        if (chat is null)
            throw UnavailableChat();

        var response = await ChatResponseEnricher.ToGrpcAsync(
            [chat], userContext.UserId, draftsStorage, usersClient, filesClient, chatListState, cancellationToken);
        return response[0];
    }

    private static RpcException UnavailableChat() =>
        new(new Status(StatusCode.NotFound, "chat_unavailable"));
}
